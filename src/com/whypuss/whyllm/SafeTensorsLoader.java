package com.whypuss.whyllm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 零第三方依賴 .safetensors 二進位解析器
 * 格式：8 bytes (uint64 LE headerLen) + headerLen bytes (UTF-8 JSON) + raw tensor bytes
 */
public class SafeTensorsLoader {

    public static class Tensor {
        public final String name;
        public final String dtype;
        public final int[] shape;
        public final float[] data;

        public Tensor(String name, String dtype, int[] shape, float[] data) {
            this.name = name;
            this.dtype = dtype;
            this.shape = shape;
            this.data = data;
        }

        public long numElements() {
            long n = 1;
            for (int d : shape) n *= d;
            return n;
        }
    }

    public static Map<String, Tensor> load(byte[] fileBytes) throws Exception {
        if (fileBytes.length < 8) {
            throw new IllegalArgumentException("無效的 .safetensors 檔案（長度不足 8 bytes）");
        }
        ByteBuffer headerLenBuf = ByteBuffer.wrap(fileBytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN);
        long headerLenLong = headerLenBuf.getLong();
        if (headerLenLong <= 0 || headerLenLong > fileBytes.length - 8) {
            throw new IllegalArgumentException("無效的 .safetensors 標頭長度: " + headerLenLong);
        }
        int headerLen = (int) headerLenLong;
        int dataBase = 8 + headerLen;

        String headerJson = new String(fileBytes, 8, headerLen, StandardCharsets.UTF_8);
        JSONObject root = new JSONObject(headerJson);

        Map<String, Tensor> tensors = new LinkedHashMap<>();
        Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("__metadata__".equals(key)) continue;

            JSONObject obj = root.getJSONObject(key);
            String dtype = obj.getString("dtype");
            JSONArray shapeArr = obj.getJSONArray("shape");
            int[] shape = new int[shapeArr.length()];
            long count = 1;
            for (int i = 0; i < shapeArr.length(); i++) {
                shape[i] = shapeArr.getInt(i);
                count *= shape[i];
            }

            JSONArray offsets = obj.getJSONArray("data_offsets");
            int start = dataBase + offsets.getInt(0);
            int end = dataBase + offsets.getInt(1);

            float[] values = null;
            if ("F32".equals(dtype)) {
                values = new float[(int) count];
                ByteBuffer bb = ByteBuffer.wrap(fileBytes, start, end - start).order(ByteOrder.LITTLE_ENDIAN);
                bb.asFloatBuffer().get(values);
            } else if ("F16".equals(dtype)) {
                values = new float[(int) count];
                ByteBuffer bb = ByteBuffer.wrap(fileBytes, start, end - start).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < values.length; i++) {
                    values[i] = halfToFloat(bb.getShort());
                }
            }
            tensors.put(key, new Tensor(key, dtype, shape, values));
        }
        return tensors;
    }

    private static float halfToFloat(short hbits) {
        int mant = hbits & 0x03ff;
        int exp = hbits & 0x7c00;
        if (exp == 0x7c00) exp = 0x3fc00;
        else if (exp != 0) {
            exp += 0x1c000;
            if (mant == 0 && exp > 0x1c400) {
                return Float.intBitsToFloat(((hbits & 0x8000) << 16) | (exp << 13));
            }
        } else if (mant != 0) {
            exp = 0x1c400;
            do {
                mant <<= 1;
                exp -= 0x400;
            } while ((mant & 0x400) == 0);
            mant &= 0x3ff;
        }
        return Float.intBitsToFloat(((hbits & 0x8000) << 16) | ((exp | mant) << 13));
    }
}
