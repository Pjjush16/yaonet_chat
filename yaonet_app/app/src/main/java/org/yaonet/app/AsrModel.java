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
     * Telegram 2026-12 开源的 TinyASR（Rust，int4 量化，GPL-3.0），75 种语言分 38 个包。
     *
     * 每个包是一个独立的模型条目：中文 37MB、日语 38MB、英西意葡 等组合包 30–40MB。
     * 真流式（边说边更新当前句）+ 说完再跑全遍上下文，标点、断句自带。
     * 模型是自有 .tzf 格式（不是 ONNX），走我们自己的 JNI 桥 libyaotinyasr.so。
     * 磁盘上要的是展开后的文件（中文 49.8MB），下载的是 .gz（37MB），落地时解压。
     */
    private static AsrModel tiny(String pack, String name, String desc, long gz, long raw) {
        return new AsrModel("tiny-" + pack,
                name + " · TinyASR",
                desc + "，边说边出字，标点断句自带",
                "流式 · TinyASR · " + desc,
                true, "cjkchar", true, true,
                new String[]{pack + ".tzf.gz"}, new long[]{gz}, new long[]{raw});
    }

    static final AsrModel TINY_zh = tiny("zh", "中文", "普通话", 37248428L, 49852403L);
    static final AsrModel TINY_ar = tiny("ar", "阿拉伯", "阿拉伯语", 31288180L, 47732701L);
    static final AsrModel TINY_yue = tiny("yue", "粤语", "粤语", 39728127L, 44359429L);
    static final AsrModel TINY_ta_te_kn_ml = tiny("ta-te-kn-ml", "达罗毗荼", "泰米尔/泰卢固/卡纳达/马拉雅拉姆", 38749394L, 43324246L);
    static final AsrModel TINY_ja = tiny("ja", "日语", "日语", 38764152L, 43302166L);
    static final AsrModel TINY_hi_mr_ur = tiny("hi-mr-ur", "印地马拉乌尔都", "印地/马拉地/乌尔都", 31845582L, 42916681L);
    static final AsrModel TINY_gu_bn_pa_si_or_as = tiny("gu-bn-pa-si-or-as", "南亚群", "古吉拉特/孟加拉/旁遮普/僧伽罗/奥里亚/阿萨姆", 38290793L, 42788832L);
    static final AsrModel TINY_nl_sv_no_da_is_af = tiny("nl-sv-no-da-is-af", "北欧日耳曼", "荷/瑞典/挪/丹/冰岛/南非荷兰", 38278216L, 42774575L);
    static final AsrModel TINY_kk_ky = tiny("kk-ky", "哈吉", "哈萨克/吉尔吉斯", 37766858L, 42249763L);
    static final AsrModel TINY_he = tiny("he", "希伯来", "希伯来语", 37799563L, 42249722L);
    static final AsrModel TINY_tt_ba = tiny("tt-ba", "鞑靼巴什", "鞑靼/巴什基尔", 37754681L, 42248672L);
    static final AsrModel TINY_ko = tiny("ko", "韩语", "韩语", 37771646L, 42241406L);
    static final AsrModel TINY_hu_fi_et = tiny("hu-fi-et", "匈芬爱", "匈牙利/芬兰/爱沙尼亚", 37774766L, 42240304L);
    static final AsrModel TINY_mn = tiny("mn", "蒙古", "蒙古语", 36715471L, 41184009L);
    static final AsrModel TINY_ka_hy = tiny("ka-hy", "格鲁吉亚", "格鲁吉亚/亚美尼亚", 36813389L, 41183471L);
    static final AsrModel TINY_th_lo = tiny("th-lo", "泰老", "泰语/老挝语", 36804870L, 41183271L);
    static final AsrModel TINY_am = tiny("am", "阿姆哈拉", "阿姆哈拉语", 36730123L, 41182851L);
    static final AsrModel TINY_be = tiny("be", "白俄", "白俄罗斯语", 36771925L, 41182431L);
    static final AsrModel TINY_tg = tiny("tg", "塔吉克", "塔吉克语", 36742394L, 41182427L);
    static final AsrModel TINY_vi = tiny("vi", "越南", "越南语", 36794068L, 41179177L);
    static final AsrModel TINY_bg_sr_hr_bs_sl_mk = tiny("bg-sr-hr-bs-sl-mk", "南斯拉夫群", "保/塞/克/波黑/斯洛文/马其顿", 36792910L, 41178617L);
    static final AsrModel TINY_tk = tiny("tk", "土库曼", "土库曼语", 36778359L, 41178490L);
    static final AsrModel TINY_ku = tiny("ku", "库尔德", "库尔德语", 36787158L, 41178347L);
    static final AsrModel TINY_lt_lv = tiny("lt-lv", "立拉", "立陶宛/拉脱维亚", 36807639L, 41175992L);
    static final AsrModel TINY_ro_sq = tiny("ro-sq", "罗阿", "罗马尼亚/阿尔巴尼亚", 36809390L, 41175750L);
    static final AsrModel TINY_my = tiny("my", "缅甸", "缅甸语", 35838550L, 40117529L);
    static final AsrModel TINY_bn = tiny("bn", "孟加拉", "孟加拉语", 35834382L, 40115488L);
    static final AsrModel TINY_fa = tiny("fa", "波斯", "波斯语", 35815690L, 40114515L);
    static final AsrModel TINY_el = tiny("el", "希腊", "希腊语", 35845004L, 40113843L);
    static final AsrModel TINY_pl_cs_sk = tiny("pl-cs-sk", "波捷斯", "波兰/捷克/斯洛伐克", 31813763L, 39697123L);
    static final AsrModel TINY_uz = tiny("uz", "乌兹别克", "乌兹别克语", 34192838L, 39151265L);
    static final AsrModel TINY_en_ru_uk = tiny("en-ru-uk", "英俄乌", "英语/俄语/乌克兰语", 33400935L, 38257705L);
    static final AsrModel TINY_id_ms = tiny("id-ms", "印尼马来", "印尼/马来语", 31307736L, 37020915L);
    static final AsrModel TINY_tr_az = tiny("tr-az", "土阿", "土耳其/阿塞拜疆", 31313496L, 37020527L);
    static final AsrModel TINY_fr_de = tiny("fr-de", "法德", "法语/德语", 32274593L, 37013290L);
    static final AsrModel TINY_en_es_it_pt = tiny("en-es-it-pt", "英西意葡", "英语/西语/意语/葡语", 32201841L, 36923569L);
    static final AsrModel TINY_en_fa = tiny("en-fa", "英波斯", "英语/波斯语", 30111631L, 34619127L);
    static final AsrModel TINY_en_km = tiny("en-km", "英高棉", "英语/高棉语", 30127841L, 34618350L);

    /** 列表顺序：TinyASR 全语种在前（中文置顶），再是 sherpa 的三套流式 + Whisper 整段。 */
    static final AsrModel[] ALL = {
            TINY_zh, TINY_yue, TINY_ja, TINY_ko,
            TINY_en_es_it_pt, TINY_en_ru_uk, TINY_en_fa, TINY_en_km,
            TINY_fr_de, TINY_nl_sv_no_da_is_af, TINY_pl_cs_sk, TINY_hu_fi_et,
            TINY_ro_sq, TINY_bg_sr_hr_bs_sl_mk, TINY_el, TINY_tr_az,
            TINY_kk_ky, TINY_uz, TINY_tt_ba, TINY_tk, TINY_tg, TINY_mn,
            TINY_ka_hy, TINY_he, TINY_ar, TINY_fa,
            TINY_hi_mr_ur, TINY_bn, TINY_gu_bn_pa_si_or_as, TINY_ta_te_kn_ml,
            TINY_my, TINY_th_lo, TINY_vi, TINY_id_ms, TINY_am, TINY_be, TINY_ku, TINY_lt_lv,
            BIEN, ZH, EN, WHISPER,
    };

    static final String DEF = "tiny-zh";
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

    // ---------------- TinyASR 多语种包内的语言选择 ----------------

    /** 组合包的语言代码（pack 名本身就是语言代码列表，如 en-es-it-pt）。 */
    static String[] packLangs(AsrModel m) {
        if (!m.tiny) return null;
        return m.id.substring("tiny-".length()).split("-");
    }

    /** 这个模型现在该用哪种语言：组合包取用户选过的那个，没选过的取包里第一个。 */
    static String langFor(Context c, AsrModel m) {
        String[] ps = packLangs(m);
        if (ps == null) return lang(c);
        String v = null;
        try {
            v = c.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("tl-" + m.id, null);
        } catch (Throwable ignored) {
        }
        if (v != null) {
            for (String p : ps) if (p.equals(v)) return v;
        }
        return ps.length == 0 ? "zh" : ps[0];
    }

    static void setLangFor(Context c, AsrModel m, String code) {
        try {
            SharedPreferences.Editor e = c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit();
            if (m.tiny) e.putString("tl-" + m.id, code);
            else e.putString("lang", code);
            e.commit();
        } catch (Throwable ignored) {
        }
    }

    static String langNameFor(Context c, AsrModel m) {
        String code = langFor(c, m);
        if (m.tiny) return cn(code);
        for (int i = 0; i < LANG_CODES.length; i++) if (LANG_CODES[i].equals(code)) return LANG_NAMES[i];
        return "自动识别";
    }

    /** 语言代码 → 中文名，覆盖 TinyASR 那 70 多种。没收录的就把代码大写顶上。 */
    static String cn(String code) {
        String v = CN.get(code);
        return v == null ? code.toUpperCase(java.util.Locale.ROOT) : v;
    }

    private static final java.util.HashMap<String, String> CN = new java.util.HashMap<>();

    static {
        String[] pairs = {
                "zh", "中文", "yue", "粤语", "ja", "日语", "ko", "韩语", "en", "英语",
                "es", "西班牙语", "it", "意大利语", "pt", "葡萄牙语", "ru", "俄语",
                "uk", "乌克兰语", "fa", "波斯语", "km", "高棉语", "fr", "法语", "de", "德语",
                "nl", "荷兰语", "sv", "瑞典语", "no", "挪威语", "da", "丹麦语", "is", "冰岛语",
                "af", "南非荷兰语", "pl", "波兰语", "cs", "捷克语", "sk", "斯洛伐克语",
                "hu", "匈牙利语", "fi", "芬兰语", "et", "爱沙尼亚语", "ro", "罗马尼亚语",
                "sq", "阿尔巴尼亚语", "bg", "保加利亚语", "sr", "塞尔维亚语", "hr", "克罗地亚语",
                "bs", "波斯尼亚语", "sl", "斯洛文尼亚语", "mk", "马其顿语", "el", "希腊语",
                "tr", "土耳其语", "az", "阿塞拜疆语", "kk", "哈萨克语", "ky", "吉尔吉斯语",
                "uz", "乌兹别克语", "tt", "鞑靼语", "ba", "巴什基尔语", "tk", "土库曼语",
                "tg", "塔吉克语", "mn", "蒙古语", "ka", "格鲁吉亚语", "hy", "亚美尼亚语",
                "he", "希伯来语", "ar", "阿拉伯语", "hi", "印地语", "mr", "马拉地语",
                "ur", "乌尔都语", "bn", "孟加拉语", "pa", "旁遮普语", "si", "僧伽罗语",
                "or", "奥里亚语", "as", "阿萨姆语", "ta", "泰米尔语", "te", "泰卢固语",
                "kn", "卡纳达语", "ml", "马拉雅拉姆语", "my", "缅甸语", "th", "泰语",
                "lo", "老挝语", "vi", "越南语", "id", "印尼语", "ms", "马来语",
                "am", "阿姆哈拉语", "be", "白俄罗斯语", "ku", "库尔德语",
                "lt", "立陶宛语", "lv", "拉脱维亚语",
        };
        for (int i = 0; i + 1 < pairs.length; i += 2) CN.put(pairs[i], pairs[i + 1]);
    }

    static void select(Context c, String id) {
        try {
            c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putString(K, id).commit();
        } catch (Throwable ignored) {
        }
    }
}
