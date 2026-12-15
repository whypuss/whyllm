package com.whypuss.whyllm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 純 Java WhyLLM-Math-5M 推論引擎（含 KV Cache，零外部 ML 框架）：
 *   - 結構：6 層 Llama (d=256, n_heads=8, head_dim=32, d_ff=688, vocab=2048)
 *   - 算子：RMSNorm + Split-Half RoPE (base=10000) + SwiGLU + Weight Tying
 *   - 執行：生成 <calc>...</calc> 後交給 MathSandbox 100% 精準計算
 */
public class WhyLLMMath5MEngine {

    private static final int VOCAB_SIZE = 2048;
    private static final int D = 256;
    private static final int N_LAYERS = 6;
    private static final int N_HEADS = 8;
    private static final int HEAD_DIM = 32;
    private static final int D_FF = 688;
    private static final int MAX_SEQ = 192;
    private static final float RMS_EPS = 1e-5f;

    private final Tokenizer2048 tokenizer;
    private final float[] tokEmb;        // [2048, 256]
    private final float[] finalNorm;     // [256]

    private final float[][] attnNorm = new float[N_LAYERS][];
    private final float[][] wq = new float[N_LAYERS][];
    private final float[][] wk = new float[N_LAYERS][];
    private final float[][] wv = new float[N_LAYERS][];
    private final float[][] wo = new float[N_LAYERS][];
    private final float[][] ffnNorm = new float[N_LAYERS][];
    private final float[][] wGate = new float[N_LAYERS][];
    private final float[][] wUp = new float[N_LAYERS][];
    private final float[][] wDown = new float[N_LAYERS][];

    private final float[][] ropeCos = new float[MAX_SEQ][HEAD_DIM / 2];
    private final float[][] ropeSin = new float[MAX_SEQ][HEAD_DIM / 2];

    private final long totalParams;

    public static class SolveResult {
        public final String calcExpr;
        public final String sandboxAnswer;
        public final String directAnswer;
        public final int generatedTokens;

        public SolveResult(String calcExpr, String sandboxAnswer, String directAnswer, int generatedTokens) {
            this.calcExpr = calcExpr;
            this.sandboxAnswer = sandboxAnswer;
            this.directAnswer = directAnswer;
            this.generatedTokens = generatedTokens;
        }
    }

    public static boolean isMath5MModel(Map<String, SafeTensorsLoader.Tensor> tensors) {
        SafeTensorsLoader.Tensor emb = tensors.get("tok_emb.weight");
        SafeTensorsLoader.Tensor q0 = tensors.get("layers.0.attn.q_proj.weight");
        SafeTensorsLoader.Tensor g5 = tensors.get("layers.5.ffn.gate_proj.weight");
        return emb != null && q0 != null && g5 != null
            && emb.shape.length == 2 && emb.shape[0] == VOCAB_SIZE && emb.shape[1] == D
            && q0.shape.length == 2 && q0.shape[0] == D && q0.shape[1] == D;
    }

    public WhyLLMMath5MEngine(Map<String, SafeTensorsLoader.Tensor> tensors, Tokenizer2048 tokenizer) {
        this.tokenizer = tokenizer;
        long sum = 0;
        for (SafeTensorsLoader.Tensor t : tensors.values()) sum += t.numElements();
        this.totalParams = sum;

        this.tokEmb = req(tensors, "tok_emb.weight");
        this.finalNorm = req(tensors, "norm.weight");

        for (int i = 0; i < N_LAYERS; i++) {
            String p = "layers." + i + ".";
            attnNorm[i] = req(tensors, p + "attn_norm.weight");
            wq[i] = req(tensors, p + "attn.q_proj.weight");
            wk[i] = req(tensors, p + "attn.k_proj.weight");
            wv[i] = req(tensors, p + "attn.v_proj.weight");
            wo[i] = req(tensors, p + "attn.o_proj.weight");
            ffnNorm[i] = req(tensors, p + "ffn_norm.weight");
            wGate[i] = req(tensors, p + "ffn.gate_proj.weight");
            wUp[i] = req(tensors, p + "ffn.up_proj.weight");
            wDown[i] = req(tensors, p + "ffn.down_proj.weight");
        }

        // 預先計算 RoPE cos/sin 表（對應 MLX nn.RoPE(traditional=False, base=10000)）
        int half = HEAD_DIM / 2;
        for (int pos = 0; pos < MAX_SEQ; pos++) {
            for (int i = 0; i < half; i++) {
                double invFreq = 1.0 / Math.pow(10000.0, (2.0 * i) / HEAD_DIM);
                double angle = pos * invFreq;
                ropeCos[pos][i] = (float) Math.cos(angle);
                ropeSin[pos][i] = (float) Math.sin(angle);
            }
        }
    }

    public long getTotalParams() {
        return totalParams;
    }

    public synchronized SolveResult solve(String question) {
        return solve(question, GenerationConfig.defaults());
    }

    public synchronized SolveResult solve(String question, GenerationConfig cfg) {
        if (cfg == null) cfg = GenerationConfig.defaults();
        String langTag = detectLangTag(question);
        String prompt = langTag + "<q>" + question.trim() + "</q><calc>";
        int[] promptIds = tokenizer.encode(prompt, true, false);

        // KV Cache: [N_LAYERS][MAX_SEQ * D]
        float[][] kCache = new float[N_LAYERS][MAX_SEQ * D];
        float[][] vCache = new float[N_LAYERS][MAX_SEQ * D];

        float[] logits = null;
        int pos = 0;
        for (int id : promptIds) {
            if (pos >= MAX_SEQ - 1) break;
            logits = forwardToken(id, pos, kCache, vCache, pos == promptIds.length - 1);
            pos++;
        }

        Random rng = (cfg.seed >= 0) ? new Random(cfg.seed) : new Random();
        List<Integer> genIds = new ArrayList<>();
        int maxNew = Math.max(8, Math.min(cfg.nPredict, MAX_SEQ - pos));
        int calcEndId = 6; // </calc>
        int ansEndId = 8;  // </ans>

        for (int step = 0; step < maxNew && pos < MAX_SEQ; step++) {
            int nextId = sampleNextToken(logits, genIds, cfg, rng);
            genIds.add(nextId);
            if (nextId == tokenizer.eosId || nextId == ansEndId) break;
            // 一旦產出 </calc> 就已足夠交給沙盒 100% 精算，立即提前結束加速 2 倍！
            if (nextId == calcEndId) break;
            logits = forwardToken(nextId, pos, kCache, vCache, true);
            pos++;
        }

        int[] allIds = new int[promptIds.length + genIds.size()];
        System.arraycopy(promptIds, 0, allIds, 0, promptIds.length);
        for (int i = 0; i < genIds.size(); i++) allIds[promptIds.length + i] = genIds.get(i);

        String fullText = tokenizer.decode(allIds, false);
        String calcExpr = extractTag(fullText, "calc");
        String directAns = extractTag(fullText, "ans");
        String sandboxAns = MathSandbox.evalCalc(calcExpr);

        return new SolveResult(calcExpr, sandboxAns, directAns, genIds.size());
    }

    private int sampleNextToken(float[] rawLogits, List<Integer> history, GenerationConfig cfg, Random rng) {
        float[] logits = Arrays.copyOf(rawLogits, rawLogits.length);

        // 1. Repeat / Frequency / Presence Penalty over last N generated tokens
        if (cfg.penaltyLastN > 0 && !history.isEmpty()
            && (cfg.penaltyRepeat > 1.0001f || cfg.penaltyFreq > 0.0001f || cfg.penaltyPresent > 0.0001f)) {
            int start = Math.max(0, history.size() - cfg.penaltyLastN);
            int[] counts = new int[VOCAB_SIZE];
            for (int i = start; i < history.size(); i++) {
                int tid = history.get(i);
                if (tid >= 0 && tid < VOCAB_SIZE) counts[tid]++;
            }
            for (int tid = 0; tid < VOCAB_SIZE; tid++) {
                int c = counts[tid];
                if (c > 0) {
                    if (cfg.penaltyRepeat > 1.0001f) {
                        logits[tid] = (logits[tid] > 0f) ? (logits[tid] / cfg.penaltyRepeat) : (logits[tid] * cfg.penaltyRepeat);
                    }
                    logits[tid] -= cfg.penaltyFreq * c + cfg.penaltyPresent;
                }
            }
        }

        // 2. Temperature <= 0 -> 確定性貪婪解碼
        if (cfg.temperature <= 0.001f) {
            return argmax(logits);
        }

        // 3. Softmax with temperature
        float invT = 1.0f / cfg.temperature;
        float maxL = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < VOCAB_SIZE; i++) {
            logits[i] *= invT;
            if (logits[i] > maxL) maxL = logits[i];
        }
        float[] probs = new float[VOCAB_SIZE];
        float sum = 0f;
        float maxProb = 0f;
        for (int i = 0; i < VOCAB_SIZE; i++) {
            float p = (float) Math.exp(logits[i] - maxL);
            probs[i] = p;
            sum += p;
            if (p > maxProb) maxProb = p;
        }
        float invSum = 1f / sum;
        maxProb *= invSum;
        for (int i = 0; i < VOCAB_SIZE; i++) probs[i] *= invSum;

        // 4. Min-P filter + Top-K + Top-P
        float minThreshold = cfg.minP * maxProb;
        Integer[] order = new Integer[VOCAB_SIZE];
        for (int i = 0; i < VOCAB_SIZE; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Float.compare(probs[b], probs[a]));

        int kLimit = Math.max(1, Math.min(cfg.topK, VOCAB_SIZE));
        float cum = 0f;
        int keep = 0;
        for (int i = 0; i < kLimit; i++) {
            int tid = order[i];
            float p = probs[tid];
            if (i > 0 && p < minThreshold) break;
            cum += p;
            keep++;
            if (cum >= cfg.topP) break;
        }
        if (keep <= 1) return order[0];

        float r = rng.nextFloat() * cum;
        float acc = 0f;
        for (int i = 0; i < keep; i++) {
            int tid = order[i];
            acc += probs[tid];
            if (acc >= r) return tid;
        }
        return order[keep - 1];
    }

    private float[] forwardToken(int tokenId, int pos, float[][] kCache, float[][] vCache, boolean computeLogits) {
        float[] x = new float[D];
        System.arraycopy(tokEmb, tokenId * D, x, 0, D);

        float[] xn = new float[D];
        float[] q = new float[D];
        float[] k = new float[D];
        float[] v = new float[D];
        float[] attnOut = new float[D];
        float[] proj = new float[D];
        float[] gate = new float[D_FF];
        float[] up = new float[D_FF];
        float[] scores = new float[pos + 1];

        float scale = (float) (1.0 / Math.sqrt(HEAD_DIM));

        for (int l = 0; l < N_LAYERS; l++) {
            // 1. Attention RMSNorm
            rmsNorm(x, attnNorm[l], xn);

            // 2. Q, K, V projections
            matVec(wq[l], xn, q, D, D);
            matVec(wk[l], xn, k, D, D);
            matVec(wv[l], xn, v, D, D);

            // 3. Split-Half RoPE on Q and K
            applyRope(q, pos);
            applyRope(k, pos);

            // 4. Write K, V into cache at pos
            System.arraycopy(k, 0, kCache[l], pos * D, D);
            System.arraycopy(v, 0, vCache[l], pos * D, D);

            // 5. Multi-Head Causal Attention
            for (int h = 0; h < N_HEADS; h++) {
                int hOff = h * HEAD_DIM;
                float maxScore = Float.NEGATIVE_INFINITY;
                for (int t = 0; t <= pos; t++) {
                    int kOff = t * D + hOff;
                    float dot = 0f;
                    for (int d = 0; d < HEAD_DIM; d++) {
                        dot += q[hOff + d] * kCache[l][kOff + d];
                    }
                    float sc = dot * scale;
                    scores[t] = sc;
                    if (sc > maxScore) maxScore = sc;
                }
                float sumExp = 0f;
                for (int t = 0; t <= pos; t++) {
                    float e = (float) Math.exp(scores[t] - maxScore);
                    scores[t] = e;
                    sumExp += e;
                }
                float invSum = 1f / sumExp;
                for (int d = 0; d < HEAD_DIM; d++) attnOut[hOff + d] = 0f;
                for (int t = 0; t <= pos; t++) {
                    float w = scores[t] * invSum;
                    int vOff = t * D + hOff;
                    for (int d = 0; d < HEAD_DIM; d++) {
                        attnOut[hOff + d] += w * vCache[l][vOff + d];
                    }
                }
            }

            // 6. Output projection + residual
            matVec(wo[l], attnOut, proj, D, D);
            for (int i = 0; i < D; i++) x[i] += proj[i];

            // 7. FFN RMSNorm + SwiGLU + residual
            rmsNorm(x, ffnNorm[l], xn);
            matVec(wGate[l], xn, gate, D_FF, D);
            matVec(wUp[l], xn, up, D_FF, D);
            for (int i = 0; i < D_FF; i++) {
                float g = gate[i];
                float silu = g / (1.0f + (float) Math.exp(-g));
                gate[i] = silu * up[i];
            }
            matVec(wDown[l], gate, proj, D, D_FF);
            for (int i = 0; i < D; i++) x[i] += proj[i];
        }

        if (!computeLogits) return null;

        rmsNorm(x, finalNorm, xn);
        float[] logits = new float[VOCAB_SIZE];
        matVec(tokEmb, xn, logits, VOCAB_SIZE, D);
        return logits;
    }

    private void applyRope(float[] vec, int pos) {
        int half = HEAD_DIM / 2;
        float[] cos = ropeCos[pos];
        float[] sin = ropeSin[pos];
        for (int h = 0; h < N_HEADS; h++) {
            int off = h * HEAD_DIM;
            for (int i = 0; i < half; i++) {
                float x1 = vec[off + i];
                float x2 = vec[off + i + half];
                float c = cos[i];
                float s = sin[i];
                vec[off + i] = x1 * c - x2 * s;
                vec[off + i + half] = x1 * s + x2 * c;
            }
        }
    }

    private static void rmsNorm(float[] x, float[] w, float[] out) {
        float ss = 0f;
        for (int i = 0; i < D; i++) ss += x[i] * x[i];
        float invRms = (float) (1.0 / Math.sqrt(ss / D + RMS_EPS));
        for (int i = 0; i < D; i++) out[i] = x[i] * invRms * w[i];
    }

    private static void matVec(float[] W, float[] x, float[] out, int outDim, int inDim) {
        for (int r = 0; r < outDim; r++) {
            int off = r * inDim;
            float sum = 0f;
            for (int c = 0; c < inDim; c++) {
                sum += W[off + c] * x[c];
            }
            out[r] = sum;
        }
    }

    private static int argmax(float[] arr) {
        int best = 0;
        float bestVal = arr[0];
        for (int i = 1; i < arr.length; i++) {
            if (arr[i] > bestVal) {
                bestVal = arr[i];
                best = i;
            }
        }
        return best;
    }

    private static String detectLangTag(String q) {
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return "<zh>";
        }
        return "<math>";
    }

    private static String extractTag(String text, String tag) {
        String sTag = "<" + tag + ">";
        String eTag = "</" + tag + ">";
        int s = text.indexOf(sTag);
        if (s == -1) return "";
        s += sTag.length();
        int e = text.indexOf(eTag, s);
        return (e == -1) ? text.substring(s).trim() : text.substring(s, e).trim();
    }

    private static float[] req(Map<String, SafeTensorsLoader.Tensor> map, String key) {
        SafeTensorsLoader.Tensor t = map.get(key);
        if (t == null || t.data == null) {
            throw new IllegalArgumentException("缺少權重張量：" + key);
        }
        return t.data;
    }
}
