package org.yaonet.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 可切换的本地语音模型清单。
 *
 * 全都来自 sherpa-onnx 官方 release（Apache-2.0），文件放在下载站
 * （GitHub Pages /asr/<id>/），不占 Worker 额度。
 *
 * 为什么不是一个模型认所有语言：流式 zipformer 是「一个词表 + 一种建模单元」，
 * 中文模型的词表里只有汉字和拼音音节，英文单词根本不在里面；多语种就只能
 * 换成 Whisper 那种非流式的模型 —— 代价是必须说完一整句才有字。
 */
public final class AsrModel {

    /** 模型 id，同时是下载站上的目录名 files/asr/<id>/。 */
    final String id;
    final String name;
    final String desc;
    /** 一行小字：类型 · 体积 · 语种。 */
    final String kind;
    /** 流式模型才用得上；Whisper 是整段识别。 */
    final boolean streaming;
    /** sherpa-onnx 的 modeling unit。 */
    final String unit;
    final String[] files;
    /** 下载站上每个文件的字节数（gz 包就是压缩后的）。 */
    final long[] sizes;
    /** 下载的是 .gz，落地要解压成去掉 .gz 的名字。 */
    final boolean gz;
    /** 走 TinyAsr（Telegram 那个 Rust 引擎），不是 sherpa-onnx。 */
    final boolean tiny;
    /** 落地后每个文件应有的字节数；非 gz 模型与 sizes 相同。 */
    final long[] raw;

    private AsrModel(String id, String name, String desc, String kind,
                     boolean streaming, String unit, String[] files, long[] sizes) {
        this(id, name, desc, kind, streaming, unit, false, false, files, sizes, sizes);
    }

    private AsrModel(String id, String name, String desc, String kind,
                     boolean streaming, String unit, boolean gz, boolean tiny,
                     String[] files, long[] sizes, long[] raw) {
        this.id = id;
        this.name = name;
        this.desc = desc;
        this.kind = kind;
        this.streaming = streaming;
        this.unit = unit;
        this.gz = gz;
        this.tiny = tiny;
        this.files = files;
        this.sizes = sizes;
        this.raw = raw;
    }

    /** 下载站上的文件名（gz 包带 .gz）。 */
    String downName(int i) {
        return files[i];
    }

    /** 落地文件名：gz 包去掉 .gz。 */
    String landName(int i) {
        return gz && files[i].endsWith(".gz") ? files[i].substring(0, files[i].length() - 3) : files[i];
    }

    /** 落地后该有多大。 */
    long landSize(int i) {
        return i < raw.length ? raw[i] : sizes[i];
    }

    long total() {
        long s = 0;
        for (long x : sizes) s += x;
        return s;
    }

    /** 中英混合：中文英文混着说都能认，默认就是它。 */
    static final AsrModel BIEN = new AsrModel("bien",
            "中英混合", "中文、英文混着说都能认，边说边出字", "流式 · 中文 + 英文",
            true, "cjkchar+bpe",
            new String[]{"encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"},
            new long[]{33028115L, 13877276L, 3228485L, 56317L});

    /** 中文专用：比混合模型对中文更准，纯中文场景省一半体积。 */
    static final AsrModel ZH = new AsrModel("zh",
            "中文专用", "纯中文更准，体积小一半，只说中文选它", "流式 · 中文",
            true, "cjkchar",
            new String[]{"encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"},
            new long[]{15366685L, 7509745L, 1795562L, 48697L});

    /** 英文专用。 */
    static final AsrModel EN = new AsrModel("en",
            "英文专用", "只说英文时更准，中文会出乱码", "流式 · 英文",
            true, "bpe",
            new String[]{"encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt"},
            new long[]{32809961L, 2092272L, 259572L, 5048L});

    /** Whisper tiny：99 种语言，但非流式 —— 松手才开始转，出字是一整段。 */
    static final AsrModel WHISPER = new AsrModel("whisper",
            "多语种（Whisper）", "日语、韩语、法语等 99 种语言；整段识别，松手才出字", "整段 · 多语种",
            false, "",
            new String[]{"encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"},
            new long[]{12937772L, 89855401L, 816730L});

    /**
     * Telegram 2026-12 开源的 TinyASR（Rust，int4 量化，GPL-3.0）。
     *
     * 跟 sherpa 那几套的区别：它是真流式（边说边更新当前句）+ 说完再跑一遍全上下文，
     * 自带标点、大写和断句，中文包压缩后 37MB、展开 50MB，比中英混合模型还小一点。
     * 模型是自有 .tzf 格式（不是 ONNX），所以走我们自己的 JNI 桥 libyaotinyasr.so。
     */
    static final AsrModel TINY = new AsrModel("tiny",
            "中文 · Telegram 引擎",
            "TinyASR：边说边出字，标点和断句自带，比老中文模型更准",
            "流式 · 中文 · TinyASR",
            true, "cjkchar", true, true,
            new String[]{"zh.tzf.gz"},
            new long[]{37248428L},
            new long[]{49852403L});

    static final AsrModel[] ALL = {TINY, BIEN, ZH, EN, WHISPER};

    static final String DEF = "bien";
    private static final String SP = "yaonet_asr";
    private static final String K = "model";

    static AsrModel byId(String id) {
        for (AsrModel m : ALL) if (m.id.equals(id)) return m;
        return BIEN;
    }

    static String selId(Context c) {
        try {
            SharedPreferences sp = c.getSharedPreferences(SP, Context.MODE_PRIVATE);
            return sp.getString(K, DEF);
        } catch (Throwable e) {
            return DEF;
        }
    }

    static AsrModel sel(Context c) {
        return byId(selId(c));
    }

    // ---------------- Whisper 的识别语言 ----------------

    /** Whisper 支持的常用语言；auto = 让模型自己判（短句容易判歪，长句还行）。 */
    static final String[] LANG_CODES = {
            "auto", "zh", "en", "ja", "ko", "yue", "fr", "de",
            "es", "ru", "pt", "ar", "th", "vi", "it", "nl", "pl", "uk", "tr", "id",
    };
    static final String[] LANG_NAMES = {
            "自动识别", "中文", "英文", "日语", "韩语", "粤语", "法语", "德语",
            "西班牙语", "俄语", "葡萄牙语", "阿拉伯语", "泰语", "越南语",
            "意大利语", "荷兰语", "波兰语", "乌克兰语", "土耳其语", "印尼语",
    };

    static String lang(Context c) {
        try {
            return c.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("lang", "auto");
        } catch (Throwable e) {
            return "auto";
        }
    }

    static void setLang(Context c, String code) {
        try {
            c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putString("lang", code).commit();
        } catch (Throwable ignored) {
        }
    }

    static String langName(Context c) {
        String v = lang(c);
        for (int i = 0; i < LANG_CODES.length; i++) if (LANG_CODES[i].equals(v)) return LANG_NAMES[i];
        return "自动识别";
    }

    static void select(Context c, String id) {
        try {
            c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putString(K, id).commit();
        } catch (Throwable ignored) {
        }
    }
}
