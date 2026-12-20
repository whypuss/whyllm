package com.whypuss.whyllm;

import android.content.SharedPreferences;

/**
 * 聊天生成採樣參數（1:1 對應 PocketPal 生成設定面板，並實際作用於 WhyLLMMath5MEngine）
 */
public class GenerationConfig {

    public int nPredict = 512;
    public float temperature = 0.0f;
    public int topK = 40;
    public float topP = 0.95f;
    public float minP = 0.05f;
    public int penaltyLastN = 64;
    public float penaltyRepeat = 1.0f;
    public float penaltyFreq = 0.0f;
    public float penaltyPresent = 0.0f;
    public int seed = -1;

    public static GenerationConfig defaults() {
        return new GenerationConfig();
    }

    public GenerationConfig copy() {
        GenerationConfig c = new GenerationConfig();
        c.nPredict = nPredict;
        c.temperature = temperature;
        c.topK = topK;
        c.topP = topP;
        c.minP = minP;
        c.penaltyLastN = penaltyLastN;
        c.penaltyRepeat = penaltyRepeat;
        c.penaltyFreq = penaltyFreq;
        c.penaltyPresent = penaltyPresent;
        c.seed = seed;
        return c;
    }

    public static GenerationConfig load(SharedPreferences p) {
        GenerationConfig c = new GenerationConfig();
        c.nPredict = p.getInt("gen_n_predict", 512);
        // 自動升級舊版 57K 數學模型遺留的過短上限（<=64），避免 Gemma 4 / Qwen 對話與網址被腰斬
        if (c.nPredict <= 64) {
            c.nPredict = 512;
        }
        c.temperature = p.getFloat("gen_temperature", 0.0f);
        c.topK = p.getInt("gen_top_k", 40);
        c.topP = p.getFloat("gen_top_p", 0.95f);
        c.minP = p.getFloat("gen_min_p", 0.05f);
        c.penaltyLastN = p.getInt("gen_penalty_last_n", 64);
        c.penaltyRepeat = p.getFloat("gen_penalty_repeat", 1.0f);
        c.penaltyFreq = p.getFloat("gen_penalty_freq", 0.0f);
        c.penaltyPresent = p.getFloat("gen_penalty_present", 0.0f);
        c.seed = p.getInt("gen_seed", -1);
        return c;
    }

    public void save(SharedPreferences p) {
        p.edit()
            .putInt("gen_n_predict", nPredict)
            .putFloat("gen_temperature", temperature)
            .putInt("gen_top_k", topK)
            .putFloat("gen_top_p", topP)
            .putFloat("gen_min_p", minP)
            .putInt("gen_penalty_last_n", penaltyLastN)
            .putFloat("gen_penalty_repeat", penaltyRepeat)
            .putFloat("gen_penalty_freq", penaltyFreq)
            .putFloat("gen_penalty_present", penaltyPresent)
            .putInt("gen_seed", seed)
            .apply();
    }
}
