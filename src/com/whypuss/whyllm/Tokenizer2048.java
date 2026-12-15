package com.whypuss.whyllm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 固定 2,048 詞表（與 Python step1_tokenizer_2048.py 100% 比特級對齊）：
 *   - 0..15   : 特殊控制標記 (<pad>, <bos>, <eos>, <q>, </q>, <calc>, </calc>, <ans>, </ans>...)
 *   - 16..271 : 完整 256 個 UTF-8 Byte 保底 (<0x00>..<0xFF>)
 *   - 272..   : 數學符號、英文、中文詞彙最長匹配
 */
public class Tokenizer2048 {

    public static final int VOCAB_SIZE = 2048;

    private final String[] idToToken = new String[VOCAB_SIZE];
    private final String[] specialTokens = new String[16];
    private final Map<ByteKey, Integer> multiTokens = new HashMap<>();
    private int maxTokenBytes = 1;

    public final int padId = 0;
    public final int bosId = 1;
    public final int eosId = 2;

    private static final class ByteKey {
        final byte[] data;
        final int hash;

        ByteKey(byte[] data) {
            this.data = data;
            this.hash = Arrays.hashCode(data);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof ByteKey) && Arrays.equals(data, ((ByteKey) o).data);
        }
    }

    public Tokenizer2048(String jsonText) throws Exception {
        JSONObject root = new JSONObject(jsonText);
        JSONArray arr = root.getJSONArray("vocab");
        if (arr.length() != VOCAB_SIZE) {
            throw new IllegalArgumentException("詞表大小必須為 2048，實際為: " + arr.length());
        }
        for (int i = 0; i < VOCAB_SIZE; i++) {
            String tok = arr.getString(i);
            idToToken[i] = tok;
            if (i < 16) {
                specialTokens[i] = tok;
            } else if (i >= 272 && !tok.startsWith("<res_")) {
                byte[] b = tok.getBytes(StandardCharsets.UTF_8);
                if (b.length > 1) {
                    multiTokens.put(new ByteKey(b), i);
                    if (b.length > maxTokenBytes) {
                        maxTokenBytes = b.length;
                    }
                }
            }
        }
    }

    public int[] encode(String text, boolean addBos, boolean addEos) {
        List<Integer> ids = new ArrayList<>();
        if (addBos) ids.add(bosId);

        int i = 0;
        int n = text.length();
        while (i < n) {
            if (text.charAt(i) == '<') {
                int matchedSpecialId = -1;
                String matchedStr = null;
                for (int s = 0; s < 16; s++) {
                    String sp = specialTokens[s];
                    if (text.startsWith(sp, i)) {
                        matchedSpecialId = s;
                        matchedStr = sp;
                        break;
                    }
                }
                if (matchedSpecialId >= 0) {
                    ids.add(matchedSpecialId);
                    i += matchedStr.length();
                    continue;
                }
            }

            int nextLt = text.indexOf('<', i + 1);
            String chunk = (nextLt == -1) ? text.substring(i) : text.substring(i, nextLt);
            byte[] raw = chunk.getBytes(StandardCharsets.UTF_8);
            int j = 0;
            int m = raw.length;
            while (j < m) {
                Integer matchedId = null;
                int maxL = Math.min(maxTokenBytes, m - j);
                for (int L = maxL; L > 1; L--) {
                    byte[] sub = Arrays.copyOfRange(raw, j, j + L);
                    Integer tid = multiTokens.get(new ByteKey(sub));
                    if (tid != null) {
                        matchedId = tid;
                        j += L;
                        break;
                    }
                }
                if (matchedId != null) {
                    ids.add(matchedId);
                } else {
                    ids.add(16 + (raw[j] & 0xFF));
                    j++;
                }
            }
            i += chunk.length();
        }

        if (addEos) ids.add(eosId);
        int[] out = new int[ids.size()];
        for (int k = 0; k < out.length; k++) out[k] = ids.get(k);
        return out;
    }

    public String decode(int[] ids, boolean skipSpecial) {
        StringBuilder sb = new StringBuilder();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();

        for (int tid : ids) {
            if (tid < 0 || tid >= VOCAB_SIZE) continue;
            if (tid < 16) {
                if (skipSpecial) continue;
                if (bos.size() > 0) {
                    sb.append(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                    bos.reset();
                }
                sb.append(idToToken[tid]);
            } else if (tid < 272) {
                bos.write(tid - 16);
            } else {
                String tok = idToToken[tid];
                if (tok.startsWith("<res_")) continue;
                byte[] b = tok.getBytes(StandardCharsets.UTF_8);
                bos.write(b, 0, b.length);
            }
        }
        if (bos.size() > 0) {
            sb.append(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
