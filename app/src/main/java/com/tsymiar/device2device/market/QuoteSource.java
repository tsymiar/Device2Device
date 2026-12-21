package com.tsymiar.device2device.market;

import android.net.Uri;
import android.util.Log;

import com.tsymiar.device2device.utils.HttpsRequest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 行情取数：对标 MyAutomatic/toolset/matkline.py 的数据源层（SOURCES / normalize_symbol /
 * candidate_sources / SOURCE_LOADERS / resolve_points）。
 *
 * 数据源按「代码形态」分类，与脚本一一对应：
 *  - tencent    A股/指数/基金   日线(原生支持区间) + 1/5/15/30/60分钟
 *  - eastmoney  东方财富        A股/期货/港股
 *  - gold       沪金主连 AU0    日线全量历史 + 分钟线，均为真实OHLC
 *  - xau        伦敦金现货      日线真实OHLC；分钟线由当日分时线+实时快照聚合
 *  - gc         纽约金 COMEX    同上
 *  - crude      纽约原油 WTI CL 同上（新浪 GlobalFuturesService）
 *  - brent      布伦特原油 OIL  同上
 *  - ng         美国天然气 NG   同上
 *  - usd        美元指数 UDI    分钟线:东财分时聚合(回退新浪外汇快照)；日线:欧洲央行汇率反算
 *  - binance    加密货币       （data-api.binance.vision 直连，无需密钥）
 *  - auto       按标的形态挑源并逐个容错回退（对应脚本 resolve_points）
 *
 * 均为免密钥公开 HTTPS 接口；回调在**主线程**执行（底层 HttpsRequest 已切回 UI 线程）。
 */
public final class QuoteSource {

    private static final String TAG = QuoteSource.class.getSimpleName();

    public static final String AUTO = "auto";
    public static final String TENCENT = "tencent";
    public static final String EAST = "eastmoney";
    public static final String GOLD = "gold";
    public static final String XAU = "xau";
    public static final String GC = "gc";
    public static final String CRUDE = "crude";
    public static final String BRENT = "brent";
    public static final String NG = "ng";
    public static final String USD = "usd";
    public static final String BINANCE = "binance";

    /** 可选数据源（UI 下拉用，顺序即展示顺序） */
    public static final String[] SOURCES = {AUTO, TENCENT, EAST, GOLD, XAU, GC, CRUDE, BRENT, NG,
            USD, BINANCE};

    /** auto 模式的尝试顺序（okx 接口在国内不可达，已移除） */
    private static final List<String> AUTO_ORDER = Arrays.asList(TENCENT, EAST, BINANCE);
    // ===== 行情页数据源下拉的合并类目 =====
    /** A股类目：腾讯 + 东财共用一个入口，取数按类目内顺序逐个容错回退 */
    public static final String ASTOCK = "astock";
    /** 黄金类目：沪金 + 伦敦金 + 纽约金 */
    public static final String GOLDSET = "goldset";
    /** 原油类目：WTI + 布伦特 */
    public static final String OILSET = "oilset";

    /**
     * 行情页 / 小部件配置共用的下拉入口列表：同属一类的源合并成一个类目入口。
     * SOURCES 保持全量不变 —— 取数层与旧配置仍兼容两类 id。
     */
    public static final String[] CATEGORIES = {AUTO, ASTOCK, GOLDSET, OILSET, NG, USD, BINANCE};

    /** 类目 -> 类目内源的尝试顺序（复用 load() 既有的级联回退机制） */
    private static final Map<String, List<String>> CATEGORY_ORDER = new LinkedHashMap<>();

    static {
        CATEGORY_ORDER.put(ASTOCK, Arrays.asList(TENCENT, EAST));
        CATEGORY_ORDER.put(GOLDSET, Arrays.asList(GOLD, XAU, GC));
        CATEGORY_ORDER.put(OILSET, Arrays.asList(CRUDE, BRENT));
    }

    /** 是否为合并类目入口 */
    public static boolean isCategory(String entry) {
        return entry != null && CATEGORY_ORDER.containsKey(entry);
    }

    /** 旧版本存的单源 id 归并到所属类目（不属于任何类目的原样返回，如 auto/ng/usd/binance） */
    public static String toCategory(String source) {
        String src = source == null ? AUTO : source;
        if (isCategory(src)) return src;
        for (Map.Entry<String, List<String>> e : CATEGORY_ORDER.entrySet()) {
            if (e.getValue().contains(src)) return e.getKey();
        }
        return src;
    }

    /** 新浪国际期货：源名 -> {K线代码, 快照代码}（脚本 SINA_FUTURES） */
    private static final Map<String, String[]> SINA_FUTURES = new LinkedHashMap<>();
    /** 支持别名/中文名选源的数据源集合（脚本 COMMODITY_SOURCES） */
    private static final java.util.Set<String> COMMODITY_SOURCES = new java.util.HashSet<>();
    /** 各数据源单次请求能返回的最大K线根数（脚本 SINGLE_REQUEST_MAX） */
    private static final Map<String, Integer> SINGLE_REQUEST_MAX = new HashMap<>();

    static {
        SINA_FUTURES.put(XAU, new String[]{"XAU", "hf_XAU"});
        SINA_FUTURES.put(GC, new String[]{"GC", "hf_GC"});
        SINA_FUTURES.put(CRUDE, new String[]{"CL", "hf_CL"});
        SINA_FUTURES.put(BRENT, new String[]{"OIL", "hf_OIL"});
        SINA_FUTURES.put(NG, new String[]{"NG", "hf_NG"});
        COMMODITY_SOURCES.addAll(SINA_FUTURES.keySet());
        COMMODITY_SOURCES.add(GOLD);
        COMMODITY_SOURCES.add(USD);
        SINGLE_REQUEST_MAX.put(TENCENT, 640);
        SINGLE_REQUEST_MAX.put(EAST, 10000);
        SINGLE_REQUEST_MAX.put(BINANCE, 1000);
    }
    // ===== 各数据源地址（脚本 SOURCES 配置） =====
    private static final String TENCENT_KLINE = "https://ifzq.gtimg.cn/appstock/app/fqkline/get";
    private static final String TENCENT_KLINE_MIRROR = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get";
    private static final String TENCENT_MINUTE = "https://ifzq.gtimg.cn/appstock/app/kline/mkline";
    private static final String TENCENT_MINUTE_MIRROR = "https://web.ifzq.gtimg.cn/appstock/app/kline/mkline";
    /**
     * 腾讯当日分时：一口气给今天（休市时是最近那个交易日）每分钟一个点，
     * 顺带在同级的 qt 里带着昨收 —— 分时图那条基准线要靠它，比再去问一次日线省。
     */
    private static final String TENCENT_INTRADAY = "https://ifzq.gtimg.cn/appstock/app/minute/query";
    private static final String TENCENT_INTRADAY_MIRROR = "https://web.ifzq.gtimg.cn/appstock/app/minute/query";
    private static final String EAST_KLINE = "https://push2his.eastmoney.com/api/qt/stock/kline/get";
    private static final String BINANCE_KLINE = "https://data-api.binance.vision/api/v3/klines";
    private static final String BINANCE_KLINE_MIRROR = "https://api.binance.com/api/v3/klines";
    /** 腾讯智能搜索：名称/拼音/代码 -> 标的（响应为 \\uXXXX 纯ASCII转义，不受编码影响） */
    private static final String TENCENT_SEARCH = "https://smartbox.gtimg.cn/s3/";
    /** 东财联想词：搜索备用（UTF-8 JSON） */
    private static final String EAST_SEARCH = "https://searchapi.eastmoney.com/api/suggest/get";
    /** 东财实时盘口：市值 / 市盈率 / 换手率（K线接口不给这些） */
    private static final String EAST_SNAPSHOT = "https://push2.eastmoney.com/api/qt/stock/get";
    /**
     * 腾讯实时盘口（GBK 文本）：东财那条 push2 常常整段不回包，而市值现在显示在 K 线的
     * 代码行上（见 KLineView），只靠一条线路时该行就常常是空的 —— 它来兜底。
     */
    private static final String TENCENT_SNAPSHOT = "https://qt.gtimg.cn/q=";
    /** 东财行情榜单：按某个字段排序取一批标的，市值热力图用它拉「市值 Top N」 */
    private static final String EAST_CLIST = "https://push2.eastmoney.com/api/qt/clist/get";
    /**
     * 新浪行情榜单：同样的「按字段排序取一批标的」，市值热力图现在以它为主。
     *
     * 只问东财一家撑不住：clist 这台常常整段不回包（同一时刻它的 push2his K 线接口又是好的），
     * 而「一屏榜单」这种场景换的那家线路整个环节都要换（见 {@link #fetchTopCaps}）。
     */
    private static final String SINA_CLIST =
            "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeData";
    /**
     * 上面那个接口的简版：字段少一半，但一次能给整套板块（普通版单页最多 100 行）。
     * 全市场涨跌家数用它 —— 一次请求换几千只票的涨跌幅。
     */
    private static final String SINA_CLIST_ALL =
            "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeDataSimple";
    /** 沪深京 A 股在新浪的板块名（含深主板 / 创业板 / 沪主板 / 科创板 / 北交所，约 5500 只） */
    private static final String SINA_HS_A = "hs_a";
    /** 沪深京 A 股（深主板 / 创业板 / 沪主板 / 科创板 / 北交所），不含 B 股、基金与新股申购 */
    private static final String EAST_CLIST_FS = "m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23,m:0+t:81+s:2048";
    /** 新浪国内期货（沪金/沪银）：var%20_ 用拼接而非格式化，避免 % 被当作格式符 */
    private static final String SINA_INNER = "https://stock2.finance.sina.com.cn/futures/api/jsonp.php/var%20_";
    /** 新浪国际期货（伦敦金/纽约金） */
    private static final String SINA_GLOBAL = "https://stock2.finance.sina.com.cn/futures/api/jsonp.php/var%20_";
    private static final String SINA_SNAPSHOT = "https://hq.sinajs.cn/list=";
    /** 东财分时(1分钟)：美元指数等没有免费历史日线的品种，用它聚合出分钟K线 */
    private static final String EAST_TRENDS = "https://push2his.eastmoney.com/api/qt/stock/trends2/get";
    /** 美元指数在东财的 secid（K线接口对 100.UDI 无数据） */
    private static final String USD_TRENDS_SECID = "100.UDI";
    /** 美元指数在新浪外汇的快照代码（东财不可达时的实时价回退，只有当前一笔） */
    private static final String USD_SINA_CODE = "DINIW";
    /** 美元兑人民币在新浪外汇的快照代码（国际金换算人民币价用） */
    private static final String USDCNY_SINA_CODE = "fx_susdcny";
    /** 欧洲央行参考汇率（免密钥）：美元指数没有免费日线源，按 ICE 官方权重反算 */
    private static final String FRANKFURTER = "https://api.frankfurter.dev/v1/";
    private static final String USDX_CURRENCIES = "EUR,JPY,GBP,CAD,SEK,CHF";
    private static final double USDX_BASE = 50.14348112;
    // ===== 周期映射与各源支持的周期 =====
    private static final Map<String, String> INTERVAL_ALIAS = new HashMap<>();
    private static final Map<String, Integer> MINUTE_STEP = new HashMap<>();
    private static final Map<String, String> TENCENT_DAILY_KEY = new HashMap<>();
    private static final Map<String, String> TENCENT_MINUTE_KEY = new HashMap<>();
    private static final Map<String, Integer> EAST_KLT = new HashMap<>();
    private static final Map<String, String> BINANCE_BAR = new HashMap<>();
    private static final Map<String, String[]> SUPPORTED = new HashMap<>();

    static {
        INTERVAL_ALIAS.put("day", "1d");
        INTERVAL_ALIAS.put("d", "1d");
        INTERVAL_ALIAS.put("1day", "1d");
        INTERVAL_ALIAS.put("week", "1w");
        INTERVAL_ALIAS.put("w", "1w");
        INTERVAL_ALIAS.put("month", "1M");
        INTERVAL_ALIAS.put("min", "1m");
        INTERVAL_ALIAS.put("1min", "1m");
        INTERVAL_ALIAS.put("hour", "1h");
        INTERVAL_ALIAS.put("1hour", "1h");
        INTERVAL_ALIAS.put("quarter", "1Q");
        INTERVAL_ALIAS.put("season", "1Q");
        INTERVAL_ALIAS.put("q", "1Q");
        INTERVAL_ALIAS.put("year", "1Y");
        INTERVAL_ALIAS.put("y", "1Y");

        MINUTE_STEP.put("1m", 1);
        MINUTE_STEP.put("5m", 5);
        MINUTE_STEP.put("15m", 15);
        MINUTE_STEP.put("30m", 30);
        MINUTE_STEP.put("60m", 60);
        MINUTE_STEP.put("1h", 60);

        TENCENT_DAILY_KEY.put("1d", "day");
        TENCENT_DAILY_KEY.put("1w", "week");
        TENCENT_DAILY_KEY.put("1M", "month");
        TENCENT_MINUTE_KEY.put("1m", "m1");
        TENCENT_MINUTE_KEY.put("5m", "m5");
        TENCENT_MINUTE_KEY.put("15m", "m15");
        TENCENT_MINUTE_KEY.put("30m", "m30");
        TENCENT_MINUTE_KEY.put("60m", "m60");
        TENCENT_MINUTE_KEY.put("1h", "m60");

        EAST_KLT.put("1m", 1);
        EAST_KLT.put("5m", 5);
        EAST_KLT.put("15m", 15);
        EAST_KLT.put("30m", 30);
        EAST_KLT.put("60m", 60);
        EAST_KLT.put("1h", 60);
        EAST_KLT.put("1d", 101);
        EAST_KLT.put("1w", 102);
        EAST_KLT.put("1M", 103);

        BINANCE_BAR.put("60m", "1h");
        // 1h 与 60m 同为 60 分钟，统一用 60m 表示「小时线」，避免下拉里出现重复项
        // 1Q=季线，1Y=年线，两者没有现成接口，由月线（或日线）聚合出来
        // 15m 也在列表里：MINUTE_STEP / TENCENT_MINUTE_KEY / EAST_KLT 都支持它

        String[] cn = {"1m", "5m", "15m", "30m", "60m", "1d", "1w", "1M", "1Q", "1Y"};
        // 新浪期货（国内/国际）只到日线；美元指数仅有东财分时，无免费日线
        // 美元指数：分钟线靠分时/快照聚合，日线及以上由汇率反算（已补齐日线支持）
        String[] futures = {"1m", "5m", "30m", "60m", "1d", "1w", "1M", "1Q", "1Y"};
        String[] usdIndex = {"1m", "5m", "15m", "30m", "60m", "1d", "1w", "1M", "1Q", "1Y"};
        SUPPORTED.put(TENCENT, cn);
        SUPPORTED.put(EAST, cn);
        SUPPORTED.put(BINANCE, new String[]{"1m", "3m", "5m", "30m", "2h", "4h",
                "6h", "8h", "12h", "1d", "3d", "1w", "1M", "1Q", "1Y"});

        SUPPORTED.put(GOLD, futures);
        SUPPORTED.put(XAU, futures);
        SUPPORTED.put(GC, futures);
        SUPPORTED.put(CRUDE, futures);
        SUPPORTED.put(BRENT, futures);
        SUPPORTED.put(NG, futures);
        // auto 用国内源的周期集合（覆盖 A股/加密/黄金的公共子集）
        SUPPORTED.put(USD, usdIndex);
        SUPPORTED.put(AUTO, cn);
    }
    // ===== 标的形态识别（auto 模式据此挑源） =====
    private static final Pattern CRYPTO = Pattern.compile("^[A-Za-z0-9]{2,12}[-/]?(?:USDT|USDC|USD|BTC|ETH)$");
    private static final Pattern DOMESTIC = Pattern.compile("^(?:sh|sz|bj|hk|us|nf_|hf_|[0-9]{6})",
            Pattern.CASE_INSENSITIVE);
    /** 商品/指数别名：输入框可直接写中文或常用写法（脚本 COMMODITY_ALIASES） */
    private static final Map<String, String> COMMODITY_ALIASES = new HashMap<>();
    /** 别名指向的标的 -> 优先数据源（脚本 SYMBOL_SOURCE_ORDER） */
    private static final Map<String, List<String>> SYMBOL_SOURCE_ORDER = new HashMap<>();
    /** 前缀匹配：别名表没收录的写法（如 au2412、原油2411）也能落到合适的数据源 */
    private static final List<Pattern> PREFIX_PATTERNS = new ArrayList<>();
    private static final List<List<String>> PREFIX_SOURCES = new ArrayList<>();

        // 贵金属
    static {
        COMMODITY_ALIASES.put("au", "AU0");
        COMMODITY_ALIASES.put("au0", "AU0");
        COMMODITY_ALIASES.put("沪金", "AU0");
        COMMODITY_ALIASES.put("黄金", "AU0");
        COMMODITY_ALIASES.put("黄金期货", "AU0");
        COMMODITY_ALIASES.put("gold", "AU0");
        COMMODITY_ALIASES.put("xau", "XAU");
        COMMODITY_ALIASES.put("xauusd", "XAU");
        COMMODITY_ALIASES.put("伦敦金", "XAU");
        COMMODITY_ALIASES.put("现货黄金", "XAU");
        COMMODITY_ALIASES.put("国际黄金", "XAU");
        COMMODITY_ALIASES.put("gc", "GC");
        COMMODITY_ALIASES.put("gc0", "GC");
        COMMODITY_ALIASES.put("comex", "GC");
        COMMODITY_ALIASES.put("纽约金", "GC");
        COMMODITY_ALIASES.put("纽约黄金", "GC");
        COMMODITY_ALIASES.put("ag", "AG0");
        COMMODITY_ALIASES.put("ag0", "AG0");
        COMMODITY_ALIASES.put("沪银", "AG0");
        COMMODITY_ALIASES.put("白银", "AG0");
        // 能源
        COMMODITY_ALIASES.put("现货白银", "AG0");
        COMMODITY_ALIASES.put("cl", "CL");
        COMMODITY_ALIASES.put("cl0", "CL");
        COMMODITY_ALIASES.put("wti", "CL");
        COMMODITY_ALIASES.put("crude", "CL");
        COMMODITY_ALIASES.put("原油", "CL");
        COMMODITY_ALIASES.put("美原油", "CL");
        COMMODITY_ALIASES.put("纽约原油", "CL");
        COMMODITY_ALIASES.put("美国原油", "CL");
        COMMODITY_ALIASES.put("oil", "OIL");
        COMMODITY_ALIASES.put("brent", "OIL");
        COMMODITY_ALIASES.put("布伦特", "OIL");
        COMMODITY_ALIASES.put("布伦特原油", "OIL");
        COMMODITY_ALIASES.put("ng", "NG");
        COMMODITY_ALIASES.put("ng0", "NG");
        COMMODITY_ALIASES.put("天然气", "NG");
        // 指数
        COMMODITY_ALIASES.put("美国天然气", "NG");
        COMMODITY_ALIASES.put("udi", "UDI");
        COMMODITY_ALIASES.put("dxy", "UDI");
        COMMODITY_ALIASES.put("usdx", "UDI");
        COMMODITY_ALIASES.put("usd", "UDI");
        COMMODITY_ALIASES.put("美元", "UDI");
        COMMODITY_ALIASES.put("美元指数", "UDI");

        SYMBOL_SOURCE_ORDER.put("AU0", Arrays.asList(GOLD, XAU, GC));
        SYMBOL_SOURCE_ORDER.put("AG0", Collections.singletonList(GOLD));
        SYMBOL_SOURCE_ORDER.put("XAU", Arrays.asList(XAU, GC));
        SYMBOL_SOURCE_ORDER.put("GC", Arrays.asList(GC, XAU));
        SYMBOL_SOURCE_ORDER.put("CL", Collections.singletonList(CRUDE));
        SYMBOL_SOURCE_ORDER.put("OIL", Collections.singletonList(BRENT));
        SYMBOL_SOURCE_ORDER.put("NG", Collections.singletonList(NG));
        SYMBOL_SOURCE_ORDER.put("UDI", Collections.singletonList(USD));

        prefix("^(?:xau|伦敦金|现货黄金|国际黄金)", XAU, GC);
        prefix("^(?:gc0?|comex|纽约金)", GC, XAU);
        prefix("^(?:au0?|ag0?|沪金|沪银|黄金|白银)", GOLD, XAU, GC);
        prefix("^(?:cl0?|wti|crude|纽约原油|美国原油|原油)", CRUDE);
        prefix("^(?:oil|brent|布伦特)", BRENT);
        prefix("^(?:ng0?|天然气)", NG);
        // 东财 secid（1.601899）：该源默认标的就是这个格式，不认它会被判成需搜索而切不过去
        prefix("^(?:udi|dxy|usdx|美元)", USD);
        prefix("^\\d+\\.\\d+$", EAST);
    }

    private static void prefix(String regex, String... sources) {
        PREFIX_PATTERNS.add(Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
        PREFIX_SOURCES.add(Arrays.asList(sources));
    }

    private static final String FULL_FMT = "yyyy-MM-dd HH:mm:ss";
    private static final SimpleDateFormat TENCENT_MINUTE_FMT = new SimpleDateFormat("yyyyMMddHHmm", Locale.US);
    private static final Pattern JSONP_BODY = Pattern.compile("\\((.*)\\)\\s*;?\\s*$", Pattern.DOTALL);
    private static final Pattern SNAPSHOT_BODY = Pattern.compile("=\"([^\"]*)\"");

    public interface Callback {
        void onLoaded(String source, String code, List<Quote> quotes);

        void onFailed(String message);
    }

    private interface StepCallback {
        void onResult(List<Quote> quotes);

        void onError(String message);
    }

    private interface Parser {
        List<Quote> parse(String body) throws Exception;
    }

    private interface TextConsumer {
        void accept(String body) throws Exception;
    }

    private QuoteSource() {
    }
    // ===== 对外：实时盘口快照（市值 / 市盈率 / 换手率） =====
    public interface SnapshotCallback {
        /** 取不到快照时回传 null（代码换不出 secid、接口失败、加密货币等） */
        void onSnapshot(Snapshot snapshot);
    }

    /**
     * 实时盘口：东财为主、腾讯兜底，拿到就回传市值等字段，都拿不到回传 null ——
     * 失败不影响 K 线本身。回调在主线程（HttpsRequest 已切回）。
     *
     * 市值要摆在 K 线的代码行上（见 KLineView），只问东财一条线路不够稳：
     * push2 这阵子常常整段不回包，一行请求换不回数，该行就一直空着。
     */
    public static void fetchSnapshot(final String code, final SnapshotCallback cb) {
        final Runnable fallback = () -> fetchTencentSnapshot(code, cb);
        String secid = toEastSecid(code);
        if (secid == null) {
            fallback.run();
            return;
        }
        String url = EAST_SNAPSHOT + "?secid=" + secid
                + "&fields=f43,f57,f58,f59,f116,f117,f162,f168,f170"
                + "&_=" + System.currentTimeMillis();
        request(url, headersFor(EAST), body -> {
            // 通了却没给市值也算没拿到：换腾讯那条再问一次，不留一行空的市值
            Snapshot snapshot = parseEastSnapshot(body);
            if (snapshot == null || snapshot.totalCap <= 0d) {
                throw new IllegalArgumentException("盘口无市值");
            }
            cb.onSnapshot(snapshot);
        }, fallback, sink());
    }

    private static Snapshot parseEastSnapshot(String body) throws Exception {
        JSONObject data = new JSONObject(body).optJSONObject("data");
        // 东财价量字段是整数：价格按 f59 给的小数位还原，比率类统一 /100
        if (data == null) return null;
        double div = Math.pow(10, data.optInt("f59", 2));
        return new Snapshot(
                data.optString("f58", ""),
                data.optDouble("f43", 0) / div,
                data.optDouble("f170", 0) / 100.0,
                data.optDouble("f116", 0),
                data.optDouble("f117", 0),
                data.optDouble("f162", 0) / 100.0,
                data.optDouble("f168", 0) / 100.0);
    }

    /** 腾讯盘口：只有 A股 / 港股这类「有股本」的标的有市值，商品 / 加密 / 外汇没有市值一说 */
    private static void fetchTencentSnapshot(final String code, final SnapshotCallback cb) {
        String symbol = tencentCode(code);
        if (!symbol.startsWith("sh") && !symbol.startsWith("sz")
                && !symbol.startsWith("bj") && !symbol.startsWith("hk")) {
            cb.onSnapshot(null);
            return;
        }
        requestGbk(TENCENT_SNAPSHOT + symbol, headersFor(TENCENT),
                body -> cb.onSnapshot(parseTencentSnapshot(body)),
                () -> cb.onSnapshot(null));
    }

    /**
     * 腾讯盘口是一行 GBK 文本：v_sh600519="1~名称~代码~现价~昨收~…"，字段以 ~ 分隔。
     * 用得上的几处：现价 3、昨收 4、涨跌% 32、换手率 38、市盈率 39、流通市值 44、总市值 45
     * —— 市值单位是「亿」，{@link Snapshot} 一律按「元」记，这里折过去。
     */
    private static Snapshot parseTencentSnapshot(String body) {
        if (body == null) return null;
        int at = body.indexOf('"');
        int end = body.lastIndexOf('"');
        if (at < 0 || end <= at) return null;
        // 列数不齐时市值记 0，不丢整份盘口
        String[] f = body.substring(at + 1, end).split("~");
        if (f.length < 40) return null;
        double price = number(f[3]);
        double prev = number(f[4]);
        double percent = prev > 0d ? (price - prev) / prev * 100d
                : (f.length > 32 ? number(f[32]) : 0d);
        double totalCap = f.length > 45 ? number(f[45]) * 1e8 : 0d;
        double floatCap = f.length > 44 ? number(f[44]) * 1e8 : 0d;
        if (price <= 0d && totalCap <= 0d) return null;
        return new Snapshot(f.length > 1 ? f[1] : "", price, percent, totalCap,
                floatCap, number(f[39]), number(f[38]));
    }

    /**
     * 代码 -> 东财 secid：A股（6 位，6/9 开头归沪市 1.，其余归深市 0.）、
     * 港股（hk + 5 位 -> 116.）、以及已经写好的 "1.600519"；其它形态返回 null。
     */
    private static String toEastSecid(String code) {
        if (code == null) return null;
        String s = code.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return null;
        if (s.matches("^\\d+\\.\\d+$")) return s;
        String market = null;
        if (s.startsWith("sh")) {
            market = "1";
            s = s.substring(2);
        } else if (s.startsWith("sz") || s.startsWith("bj")) {
            market = "0";
            s = s.substring(2);
        } else if (s.startsWith("hk")) {
            market = "116";
            s = s.substring(2);
        }
        if (!s.matches("\\d+")) return null;
        if (market == null) {
            if (s.length() != 6) return null;
            char c = s.charAt(0);
            market = (c == '6' || c == '9') ? "1" : "0";
        }
        return market + "." + s;
    }
    // ===== 对外：沪深京 A 股市值榜（桌面热力图小部件用） =====
    public interface CapListCallback {
        void onResult(List<CapRow> rows);

        void onError(String message);
    }

    /**
     * 沪深京 A 股按总市值倒序的头几名（当天该时点的快照）。
     *
     * 新浪榜单为主，东财 clist 兜底。两家是两套字段口径，整份榜单都得来自同一家 ——
     * 拼着用会把"半份错误的数据"摊到每一格里，看着还挺正常，比直接失败更难发现。
     * 回调在主线程（HttpsRequest 已切回）。
     *
     * @param limit 要几条（夹到 1..100：桌面格子放不下更多，请求也会跟着变慢）
     */
    public static void fetchTopCaps(final int limit, final CapListCallback cb) {
        final int rows = Math.max(1, Math.min(limit, 100));
        fetchSinaCaps(rows, cb, () -> loadClist(eastCapUrl(rows), rows, cb, true));
    }

    /** 东财那条市值榜地址（现在是兜底线路） */
        // po=1 倒序、fid=f20 按总市值排、fltt=2 让比率字段直接给小数
    private static String eastCapUrl(int rows) {
        return EAST_CLIST + "?pn=1&pz=" + rows + "&po=1&np=1&fltt=2&invt=2&fid=f20"
                + "&fs=" + Uri.encode(EAST_CLIST_FS)
                + "&fields=f12,f13,f14,f3,f20,f21"
                + "&_=" + System.currentTimeMillis();
    }

    /**
     * 新浪的市值榜：sort=mktcap + asc=0 就是总市值倒序，单页最多 100 行。
     * 一份响应里就有代码 / 名称 / 涨跌 / 市值，不必再像东财那样问两遍。
     */
    private static void fetchSinaCaps(int limit, final CapListCallback cb, Runnable retry) {
        String url = SINA_CLIST + "?page=1&num=" + limit + "&sort=mktcap&asc=0&node=" + SINA_HS_A
                + "&_=" + System.currentTimeMillis();
        request(url, sinaHeaders(), new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                cb.onResult(finishCapList(parseSinaCaps(body), limit));
            }
        }, retry, sink());
    }

    /**
     * 新浪榜单行：symbol=sh600519 / code=600519 / name=名称（\\uXXXX 转义，JSONObject 会还原）
     * / changepercent=涨跌幅% / mktcap=总市值（单位：万元）/ nmc=流通市值。
     */
    private static List<CapRow> parseSinaCaps(String body) throws Exception {
        JSONArray rows = new JSONArray(body);
        List<CapRow> out = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.optJSONObject(i);
            if (item == null) continue;
            String symbol = item.optString("symbol", "").trim();
            String name = item.optString("name", "").trim();
            String code = item.optString("code", "").trim();
            if (code.isEmpty()) code = digitsOf(symbol);
            // 新浪的市值单位是万元，榜单一律折成「元」，与 Snapshot 口径一致
            if (code.isEmpty() && name.isEmpty()) continue;
            double cap = number(item.opt("mktcap")) * 1e4;
            if (cap <= 0d) cap = number(item.opt("nmc")) * 1e4;      // 总市值没给就用流通市值
            double percent = number(item.opt("changepercent"));
            out.add(new CapRow(code, name, percent, cap, toEastSecid(symbol)));
        }
        return out;
    }

    /**
     * 榜单收尾（两家源共用）：给没市值的行补兜底值 → 按市值倒序 → 截断到 limit。
     * 顺序这一校验不能省：接口按给定域排序，中间插了停牌 / 没取到值的行时不一定严格倒序，
     * 而热力图的面积全靠这个顺序，乱序会画成歪的。
     */
    private static List<CapRow> finishCapList(List<CapRow> rows, int limit) {
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("市值榜单无数据");
        List<CapRow> filled = fillMissingCap(rows);
        Collections.sort(filled, (a, b) -> Double.compare(b.totalCap, a.totalCap));
        Log.i(TAG, "市值榜取到 " + filled.size() + " 行");
        return filled.size() > limit ? new ArrayList<>(filled.subList(0, limit)) : filled;
    }

    /**
     * 沪深京全市场的涨跌家数。
     *
     * 这不能拿市值榜来数：榜单是按市值取的前几十只，照它统计出来的家数只代表头部，
     * 全市场会被数成「只有三十来只在动」。所以单独拉一次全市场快照，
     * 字段只要代码与涨跌幅，五千多行也就几十 KB。
     */
    public static void fetchMarketBreadth(final BreadthCallback cb) {
        fetchSinaBreadth(cb, () -> fetchEastBreadth(cb));
    }

    /**
     * 新浪的整套板块行情（一次五千多行）：行里只有涨跌幅用得上，逐条累加出家数。
     * gzip 之后三百多 KB —— 一次请求换几千只票的涨跌，比挨个问划算得多。
     */
    private static void fetchSinaBreadth(final BreadthCallback cb, Runnable retry) {
        String url = SINA_CLIST_ALL + "?page=1&num=" + BREADTH_ROWS + "&sort=changepercent&asc=0"
                + "&node=" + SINA_HS_A + "&_=" + System.currentTimeMillis();
        request(url, sinaHeaders(), new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                cb.onResult(parseSinaBreadth(body));
            }
        }, retry, sink());
    }

    /** 东财那条全市场行情（现在的兜底线路） */
    private static void fetchEastBreadth(final BreadthCallback cb) {
        String url = EAST_CLIST + "?pn=1&pz=" + BREADTH_ROWS + "&po=1&np=1&fltt=2&invt=2&fid=f3"
                + "&fs=" + Uri.encode(EAST_CLIST_FS)
                + "&fields=f12,f3"
                + "&_=" + System.currentTimeMillis();
        request(url, headersFor(EAST), new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                cb.onResult(parseBreadth(body));
            }
        }, new Runnable() {
            @Override
            public void run() {
                cb.onError("全市场家数不可用");
            }
        }, sink());
    }

    /** 新浪的涨跌幅字段叫 changepercent（有时是字符串），与东财的 f3 只是名字不同 */
    private static Breadth parseSinaBreadth(String body) throws Exception {
        JSONArray rows = new JSONArray(body);
        int[] tally = new int[3];
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.optJSONObject(i);
            if (item == null) continue;
            count(number(item.opt("changepercent")), tally);
        }
        return logBreadth(tally);
    }

    /** 沪深京 A 股现在的总数略多于五千，留些余量给新股 */
    private static final int BREADTH_ROWS = 6000;

    /** 全市场涨跌家数 */
    public static final class Breadth {
        public final int up;
        public final int down;
        public final int flat;

        Breadth(int up, int down, int flat) {
            this.up = up;
            this.down = down;
            this.flat = flat;
        }
    }

    public interface BreadthCallback {
        void onResult(Breadth breadth);

        void onError(String message);
    }

    private static Breadth parseBreadth(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null) throw new IllegalArgumentException("全市场家数无数据");
        int[] tally = new int[3];
        JSONArray diff = data.optJSONArray("diff");
        if (diff != null) {
            for (int i = 0; i < diff.length(); i++) tally(diff.optJSONObject(i), tally);
        } else {
            JSONObject map = data.optJSONObject("diff");
            if (map != null) {
                Iterator<String> keys = map.keys();
                while (keys.hasNext()) tally(map.optJSONObject(keys.next()), tally);
            }
        }
        return logBreadth(tally);
    }

    private static Breadth logBreadth(int[] tally) {
        if (tally[0] + tally[1] + tally[2] == 0) throw new IllegalArgumentException("全市场家数无数据");
        Breadth breadth = new Breadth(tally[0], tally[1], tally[2]);
        Log.i(TAG, "全市场家数 涨" + breadth.up + " 跌" + breadth.down + " 平" + breadth.flat);
        return breadth;
    }

    /**
     * 归个类：涨 / 跌 / 平。停牌与接口漏给的是「-」或空，
     * 取不到值按 0 走，落到平盘 —— 它确实也没动。
     */
    private static void tally(JSONObject item, int[] tally) {
        if (item == null) return;
        count(item.optDouble("f3", 0d), tally);
    }

    private static void count(double percent, int[] tally) {
        if (percent > 0.0001) tally[0]++;
        else if (percent < -0.0001) tally[1]++;
        else tally[2]++;
    }

    /** {@code request} 要一个 StepCallback 才给调，实际上它只走 consumer / retry 两条路 */
    private static StepCallback sink() {
        return new StepCallback() {
            @Override
            public void onResult(List<Quote> quotes) {
            }

            @Override
            public void onError(String message) {
            }
        };
    }

    /** push2 那台不通就换 82 这台再试一次（东财自己的分机），两次都挂才算失败 */
    private static void loadClist(String url, int limit, CapListCallback cb, boolean retry) {
        request(url, headersFor(EAST), body -> {
            List<CapRow> rows = parseClist(body, limit);
            if (rows.isEmpty()) throw new IllegalArgumentException("市值榜单无数据");
            cb.onResult(rows);
        }, () -> {
            if (retry) loadClist(url.replace("push2.", "82.push2."), limit, cb, false);
            else cb.onError("市值榜单接口不可用");
        }, new StepCallback() {
            @Override
            public void onResult(List<Quote> quotes) {
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        });
    }

    /**
     * clist 响应：{@code {rc:0, data:{total:…, diff:[{f12:代码, f13:市场, f14:名称,
     * f3:涨跌幅, f20:市值}]}}}。diff 也可能是按下标做 key 的对象，两种形态都收。
     */
    private static List<CapRow> parseClist(String body, int limit) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null) throw new IllegalArgumentException("市值榜单无数据");
        List<CapRow> rows = new ArrayList<>();
        JSONArray diff = data.optJSONArray("diff");
        if (diff != null) {
            for (int i = 0; i < diff.length(); i++) {
                CapRow row = capRow(diff.optJSONObject(i));
                if (row != null) rows.add(row);
            }
        } else {
            JSONObject map = data.optJSONObject("diff");
            if (map != null) {
                Iterator<String> keys = map.keys();
                while (keys.hasNext()) {
                    CapRow row = capRow(map.optJSONObject(keys.next()));
                    if (row != null) rows.add(row);
                }
            }
        }
        return finishCapList(rows, limit);
    }

    /** 没有市值（新股未上市 / 接口漏给了 f20 f21）的行补兜底值，保证它还能占一格 */
    private static List<CapRow> fillMissingCap(List<CapRow> rows) {
        double min = 0d;
        for (CapRow row : rows) {
            if (row.totalCap > 0d && (min <= 0d || row.totalCap < min)) min = row.totalCap;
        }
        if (min <= 0d) return rows;
        List<CapRow> filled = new ArrayList<>(rows.size());
        for (CapRow row : rows) {
            filled.add(row.totalCap > 0d ? row
                    : new CapRow(row.code, row.name, row.changePercent, min / 8d, row.secid));
        }
        return filled;
    }

    /** 单榜行；连代码和名称都没有的行没法认，丢掉（市值缺失由 fillMissingCap 兜底） */
    private static CapRow capRow(JSONObject item) {
        if (item == null) return null;
        String code = item.optString("f12", "").trim();
        String name = item.optString("f14", "").trim();
        if (code.isEmpty() && name.isEmpty()) return null;
        double cap = number(item.opt("f20"));
        if (cap <= 0d) cap = number(item.opt("f21"));       // 总市值没给就用流通市值，热力图只要相对比例
        // fltt=2 没生效时东财给的是百分比×100；这些大市值票单日不可能走到 ±100%，据此兜回来
        double percent = number(item.opt("f3"));
        if (Math.abs(percent) > 100.0) percent /= 100.0;
        String secid = code.isEmpty() ? ""
                : (((int) number(item.opt("f13")) == 1 ? "1." : "0.") + code);
        return new CapRow(code, name, percent, cap, secid);
    }

    /**
     * 东财的数值字段是三种形态：Number、纯数字字符串、带单位的格式化字符串
     * （"3.25万亿" / "123,456,789"），缺值给 "-"。一律换算成「元」。
     */
    private static double number(Object raw) {
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        if (!(raw instanceof String)) return 0.0;
        String text = ((String) raw).trim().replace(",", "");
        if (text.isEmpty() || "-".equals(text)) return 0.0;
        try {
            if (text.endsWith("万亿")) return safe(text.substring(0, text.length() - 2)) * 1e12;
            if (text.endsWith("亿")) return safe(text.substring(0, text.length() - 1)) * 1e8;
            if (text.endsWith("万")) return safe(text.substring(0, text.length() - 1)) * 1e4;
            return safe(text);
        } catch (Exception e) {
            return 0.0;
        }
    }
    // ===== 对外：UI 用的元信息 =====
    /** 下拉标题：源名 + 覆盖范围（合并类目注明包含的源） */
    public static String label(String source) {
        switch (source == null ? AUTO : source) {
            case ASTOCK:
                return "A股(腾讯/东财)";
            case GOLDSET:
                return "黄金(沪金/伦敦金/纽约金)";
            case OILSET:
                return "原油(WTI/布伦特)";
            case TENCENT:
                return "tencent   A股/指数/基金";
            case EAST:
                return "eastmoney 东方财富";
            case GOLD:
                return "gold      沪金主连 AU0";
            case XAU:
                return "xau       伦敦金现货";
            case GC:
                return "gc        纽约金 COMEX";
            case CRUDE:
                return "crude     纽约原油 WTI";
            case BRENT:
                return "brent     布伦特原油";
            case NG:
                return "ng        美国天然气";
            case USD:
                return "usd       美元指数";
            case BINANCE:
                return "binance   加密货币";
            default:
                return "auto      自动识别";
        }
    }

    /** 代码输入框提示：按源分类给出该源的代码写法（合并类目给全类通用的写法） */
    public static String symbolHint(String source) {
        switch (source == null ? AUTO : source) {
            case ASTOCK:
                return "A股：紫金矿业 / zjky / 601899（腾讯/东财自动回退）";
            case GOLDSET:
                return "黄金：沪金 / 现货黄金 / XAU / 纽约金 / GC";
            case OILSET:
                return "原油：CL / WTI / 原油 / 布伦特 / OIL";
            case TENCENT:
                return "A股名称或代码：紫金矿业 / zjky / sh601899";
            case EAST:
                return "A股/期货/港股：1.601899 / 601899 / 0.000001";
            case GOLD:
                return "沪金沪银：AU0 / 沪金 / 黄金 / AG0 / 白银";
            case XAU:
                return "伦敦金：XAU / 伦敦金 / 现货黄金";
            case GC:
                return "纽约金：GC / 纽约金 / COMEX";
            case CRUDE:
                return "WTI原油：CL / 原油 / 美原油 / WTI";
            case BRENT:
                return "布伦特原油：OIL / 布伦特 / BRENT";
            case NG:
                return "天然气：NG / 天然气";
            case USD:
                return "美元指数：UDI / DXY / 美元";
            case BINANCE:
                return "加密货币：BTCUSDT / ETHUSDT";
            default:
                return "自动识别：工商银行 / 601899 / BTCUSDT / 沪金 / 伦敦金";
        }
    }

    public static String defaultSymbol(String source) {
        switch (source == null ? AUTO : source) {
            case ASTOCK:
                return "sh601899";
            case GOLDSET:
                return "XAU";
            case OILSET:
                return "CL";
            case TENCENT:
                return "sh601899";
            case EAST:
                return "1.601899";
            case GOLD:
                return "AU0";
            case XAU:
                return "XAU";
            case GC:
                return "GC";
            case CRUDE:
                return "CL";
            case BRENT:
                return "OIL";
            case NG:
                return "NG";
            case USD:
                return "UDI";
            case BINANCE:
                return "BTCUSDT";
            default:
                return "sh601398";
        }
    }

    /** 是否为商品 / 指数源（gold/xau/gc/crude/brent/ng/usd；黄金/原油合并类目也算） */
    public static boolean isCommodity(String source) {
        if (isCategory(source)) return !ASTOCK.equals(source);
        return COMMODITY_SOURCES.contains(source);
    }

    /**
     * 大致是否处于交易时段（北京时间粗判，休市时自动更新降频）：
     * 加密货币 7×24；A股/基金工作日 9:30-11:30 / 13:00-15:00（含竞价缓冲）；
     * 商品/外汇近似工作日连续、周末休市；auto 按标的形态分流。
     */
    public static boolean marketOpen(String source, String symbol) {
        String src = source == null ? AUTO : source;
        String sym = symbol == null ? "" : symbol.trim();
        if (BINANCE.equals(src) || CRYPTO.matcher(sym).matches()) return true;
        Calendar now = Calendar.getInstance(TimeZone.getTimeZone("GMT+8"));
        int dow = now.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false;
        boolean domestic = TENCENT.equals(src) || EAST.equals(src) || ASTOCK.equals(src)
                || (AUTO.equals(src) && DOMESTIC.matcher(sym).find());
        if (!domestic) return true;     // 商品/外汇/其余：工作日近似连续交易
        int hm = now.get(Calendar.HOUR_OF_DAY) * 100 + now.get(Calendar.MINUTE);
        return (hm >= 915 && hm <= 1135) || (hm >= 1255 && hm <= 1505);
    }

    /** 输入框里已填的标的形态是否属于该数据源（切换数据源时用于判断是否替换为默认代码） */
    public static boolean accepts(String source, String symbol) {
        String text = symbol == null ? "" : symbol.trim();
        if (text.isEmpty()) return true;
            // 合并类目：A股类只认 A股/指数代码形态；商品类认别名/合约写法，
            // A股与加密代码都判不接 —— 选标的搜到股票时好自动切回 A股类目
        if (isCategory(source)) {
            if (ASTOCK.equals(source)) return DOMESTIC.matcher(text).find();
            boolean domestic = DOMESTIC.matcher(text).find();
            boolean crypto = CRYPTO.matcher(text.toUpperCase(Locale.US)).matches();
            return !domestic && !crypto;
        }
        if (COMMODITY_SOURCES.contains(source)) {
            String target = COMMODITY_ALIASES.get(text.toLowerCase(Locale.US));
            List<String> order = target == null ? null : SYMBOL_SOURCE_ORDER.get(target);
            if (order != null) return order.contains(source);
            for (int i = 0; i < PREFIX_PATTERNS.size(); i++) {
                if (PREFIX_PATTERNS.get(i).matcher(text).find()) {
                    return PREFIX_SOURCES.get(i).contains(source);
                }
            }
            return true;
        }
        if (BINANCE.equals(source)) {
            return CRYPTO.matcher(text.toUpperCase(Locale.US)).matches();
        }
        return DOMESTIC.matcher(text).find();
    }

    /** 该源支持的周期（UI 根据所选源重建下拉）；合并类目取成员周期的并集（按出现顺序去重） */
    public static String[] intervals(String source) {
        String[] list = SUPPORTED.get(source == null ? AUTO : source);
        if (list == null && isCategory(source)) {
            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>();
            for (String member : CATEGORY_ORDER.get(source)) {
                String[] sub = SUPPORTED.get(member);
                if (sub != null) merged.addAll(Arrays.asList(sub));
            }
            if (!merged.isEmpty()) return merged.toArray(new String[0]);
        }
        return list == null ? SUPPORTED.get(AUTO) : list;
    }

    /** 下拉里给人看的周期名：季/年/月/周/日给中文，分钟线与小时线保持 5m / 1h 这类写法 */
    public static String intervalLabel(String interval) {
        if (interval == null) return "";
            // 1m 现在是当日分时图（见 fetchIntraday），叫「分时线」才不至于让人以为是一分钟一根的蜡烛
        switch (interval) {
            case "1m":
                return "分时线";
            case "1Q":
                return "季K";
            case "60m":
            case "1h":
                return "1h";
            case "1Y":
                return "年K";
            case "1M":
                return "月K";
            case "1w":
                return "周K";
            case "1d":
                return "日K";
            default:
                return interval;
        }
    }
    // ===== 对外：取数 =====
    public static void load(String source, String symbol, String interval, int limit, Callback callback) {
        List<String> names = candidates(source, symbol);
        step(new ArrayDeque<>(names), symbol, interval, limit, callback, new ArrayList<String>());
    }
    // ===== 对外：当日分时 =====
    /**
     * 当日分时：今天（休市时是最近那个交易日）每分钟一个点，外加昨收 —— 那条基准线的前提。
     *
     * 它不能用 1m K 线顶替：1m K 线是「最近几百根分钟线」，一天就有 240 根，
     * 取 320 根画出来是跨天的一串，与行情软件里那条从左边开盘价画到现在的分时完全不是一回事。
     * 每条线路都自带昨收（腾讯在 qt 里、东财在 preSettlement 里），退到最后那条路线也能从
     * 「上一天最后一根」推出来 —— 昨收不在数据中时只能另行提供。
     */
    public interface IntradayCallback {
        void onResult(List<Quote> quotes, float prevClose);

        void onError(String message);
    }

    public static void fetchIntraday(String source, String symbol, IntradayCallback cb) {
        stepIntraday(new ArrayDeque<>(candidates(source, symbol)), symbol,
                new ArrayList<String>(), cb);
    }

    private static void stepIntraday(final Queue<String> pending, final String symbol,
                                     final List<String> errors, final IntradayCallback cb) {
        if (pending.isEmpty()) {
            cb.onError(errors.isEmpty() ? "分时接口不可用" : join(errors));
            return;
        }
        final String name = pending.poll();
        // 该数据源未取到时切换至下一个源，避免将「取不到」作为结果返回上层
        final String code = normalizeSymbol(name, symbol);
        final Runnable next = new Runnable() {
            @Override
            public void run() {
                errors.add(name + ": 无分时数据");
                stepIntraday(pending, symbol, errors, cb);
            }
        };
        if (TENCENT.equals(name)) {
            loadTencentIntraday(code, next, cb);
            return;
        }
        if (EAST.equals(name)) {
            loadEastIntraday(code, next, cb);
            return;
        }
        loadMinuteIntraday(name, code, next, cb);
    }

    /** 腾讯分时：一天一个请求给全部点位，昨收在同级的 qt 里（省掉再问一次日线） */
    private static void loadTencentIntraday(final String code, Runnable retry,
                                            final IntradayCallback cb) {
        fetchIntradayUrl(new ArrayDeque<>(Arrays.asList(
                        TENCENT_INTRADAY + "?code=" + code,
                        TENCENT_INTRADAY_MIRROR + "?code=" + code)),
                headersFor(TENCENT), new BodyHandler() {
                    @Override
                    public void accept(String body) throws Exception {
                        List<Quote> quotes = parseTencentIntraday(body, code);
                        if (quotes.isEmpty()) throw new IllegalArgumentException("分时无数据");
                        cb.onResult(quotes, tencentPrevClose(body, code));
                    }
                }, retry);
    }

    /**
     * 东财分时（trends2）：trends 自带开高低，比腾讯的接口细；作为腾讯之外的第二条线路。
     * 它的昨收（data.preSettlement）有时给 0（这台机器近期的毛病），那种情况下
     * 基准线退回 KLineView 自己的推算 —— 分时照样出图，只是那条线按当日开盘画。
     */
    private static void loadEastIntraday(String code, Runnable retry, final IntradayCallback cb) {
        final String secid = toEastSecid(code);
        if (secid == null) {
            retry.run();
            return;
        }
        String url = EAST_TRENDS + "?secid=" + secid
                + "&fields1=f1,f2,f3,f4,f5"
                + "&fields2=f51,f52,f53,f54,f55,f56,f57,f58"
                + "&iscr=0&ndays=1&_=" + System.currentTimeMillis();
        request(url, headersFor(EAST), new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                JSONObject data = new JSONObject(body).optJSONObject("data");
                List<Quote> quotes = parseEastIntraday(data);
                if (quotes.isEmpty()) throw new IllegalArgumentException("分时无数据");
                cb.onResult(quotes, (float) (data == null ? 0d : data.optDouble("preSettlement", 0d)));
            }
        }, retry, sink());
    }

    /**
     * 没有分时接口的品类（加密 / 外盘商品）：顺着自己的线路取 1m K 线，
     * 再按日期切出「最后一天」对应的那一段 —— 一段 Segment 能还原出同样的分时形状。
     */
    private static void loadMinuteIntraday(final String name, final String code, final Runnable retry,
                                           final IntradayCallback cb) {
        loadOne(name, code, "1m", INTRADAY_BARS, new StepCallback() {
            @Override
            public void onResult(List<Quote> quotes) {
                List<Quote> clean = dropFuturePoints(sanitize(quotes));
                List<Quote> today = lastDayOnly(clean);
                if (today.isEmpty()) {
                    retry.run();
                    return;
                }
                cb.onResult(today, lastCloseBefore(clean, dayPart(today.get(0).time)));
            }

            @Override
            public void onError(String message) {
                retry.run();
            }
        });
    }

    /** 兜底那条路要取多少根 1m 才够覆盖一天：A股 240，加密 1440（各源单请求上限由 buildUrls 再夹一次） */
    private static final int INTRADAY_BARS = 1440;

    /** 分时专用取数：主 / 镜像依次尝试，响应整份交给 handler（昨收和点位在同一个包里） */
    private static void fetchIntradayUrl(final Queue<String> urls, HashMap<String, String> headers,
                                         final BodyHandler handler, final Runnable fail) {
        if (urls.isEmpty()) {
            fail.run();
            return;
        }
        final String url = urls.poll();
        request(url, headers, new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                handler.accept(body);
            }
        }, () -> fetchIntradayUrl(urls, headers, handler, fail), sink());
    }

    private interface BodyHandler {
        void accept(String body) throws Exception;
    }

    /**
     * 腾讯分时：data[code].data = {date:'20261016', data:['0930 1311.57 335 43937595.00', …]}。
     * 一行只有该分钟的价格（没有开高低），按相邻两点连成K线：开取上一点、高低取两极值。
     */
    private static List<Quote> parseTencentIntraday(String body, String code) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        JSONObject block = data == null ? null : data.optJSONObject(code);
        if (block == null && data != null) {
            Iterator<String> keys = data.keys();
            if (keys.hasNext()) block = data.optJSONObject(keys.next());
        }
        JSONObject minute = block == null ? null : block.optJSONObject("data");
        JSONArray rows = minute == null ? null : minute.optJSONArray("data");
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("分时接口无数据");
        String day = dayFromCompact(minute.optString("date", ""));
        List<Quote> quotes = new ArrayList<>(rows.length());
        float previous = 0f;
        double cumulative = 0d;
        for (int i = 0; i < rows.length(); i++) {
            String[] parts = String.valueOf(rows.opt(i)).trim().split("\\s+");
            if (parts.length < 2) continue;
            float price = (float) safe(parts[1]);
            // 成交量是开盘至今的累计值，差分出来的才是该分钟的量
            if (price <= 0f) continue;
            double volume = parts.length > 2 ? safe(parts[2]) : 0d;
            float open = previous > 0f ? previous : price;
            quotes.add(new Quote(day + " " + clockOf(parts[0]) + ":00", open,
                    Math.max(open, price), Math.min(open, price), price,
                    (float) Math.max(0d, volume - cumulative), price));
            cumulative = volume;
            previous = price;
        }
        return sanitize(quotes);
    }

    /** 腾讯 qt 数组里的第 5 项就是昨收（0=市场 1=名称 2=代码 3=现价 4=昨收 5=今开） */
    private static float tencentPrevClose(String body, String code) throws Exception {
        JSONObject data = new JSONObject(body).optJSONObject("data");
        JSONObject block = data == null ? null : data.optJSONObject(code);
        JSONObject qt = block == null ? null : block.optJSONObject("qt");
        JSONArray row = qt == null ? null : qt.optJSONArray(code);
        return row == null || row.length() < 5 ? 0f : (float) row.optDouble(4, 0d);
    }

    /** 东财分时：data.trends 每行 "2026-10-16 09:30,开,收,高,低,量,额,均价"（自带开高低，比腾讯的接口细） */
    private static List<Quote> parseEastIntraday(JSONObject data) throws Exception {
        JSONArray rows = data == null ? null : data.optJSONArray("trends");
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("分时接口无数据");
        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            String[] parts = String.valueOf(rows.opt(i)).split(",");
            if (parts.length < 6) continue;
            quotes.add(new Quote(normalizeDay(parts[0].trim()),
                    (float) safe(parts[1]), (float) safe(parts[3]), (float) safe(parts[4]),
                    (float) safe(parts[2]), (float) safe(parts[5]),
                    parts.length > 6 ? (float) safe(parts[6]) : (float) safe(parts[2])));
        }
        return sanitize(quotes);
    }

    /** 只留最后一个交易日对应的那一段（24 小时市场里就是最后一个自然日） */
    private static List<Quote> lastDayOnly(List<Quote> quotes) {
        List<Quote> out = new ArrayList<>();
        if (quotes == null || quotes.isEmpty()) return out;
        String day = dayPart(quotes.get(quotes.size() - 1).time);
        if (day == null) return quotes;
        for (Quote quote : quotes) {
            if (day.equals(dayPart(quote.time))) out.add(quote);
        }
        return out;
    }

    /** 这批数据里某一天之前最后一根的收盘价 —— 分时图要的「昨收」 */
    private static float lastCloseBefore(List<Quote> quotes, String day) {
        if (quotes == null || day == null) return 0f;
        float previous = 0f;
        for (Quote quote : quotes) {
            if (day.equals(dayPart(quote.time))) return previous;
            if (quote.close > 0f) previous = quote.close;
        }
        return previous;
    }

    private static String dayPart(String time) {
        return time == null || time.length() < 10 ? null : time.substring(0, 10);
    }

    /** '20261016' -> '2026-10-16'（写不出来就退回原样，时间戳乱了一段点而已，不值得失败） */
    private static String dayFromCompact(String text) {
        String digits = digitsOf(text == null ? "" : text);
        return digits.length() >= 8
                ? digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8)
                : text;
    }

    /** '0930' -> '09:30' */
    private static String clockOf(String text) {
        String digits = digitsOf(text == null ? "" : text);
        if (digits.length() < 4) return text == null ? "" : text;
        return digits.substring(0, 2) + ":" + digits.substring(2, 4);
    }
    // ===== 对外：黄金的人民币价（元/克） =====
    /** 1 金衡盎司 = 31.1034768 克：国际金（美元/盎司）换算成元/克要除它 */
    public static final float OUNCE_GRAMS = 31.1034768f;

    /** 汇率缓存有效期：一天也就动一点，别每次刷新都多打一个请求 */
    private static final long FX_TTL_MS = 10 * 60 * 1000L;
    private static volatile float sUsdCny = 0f;
    private static volatile long sUsdCnyAt = 0L;

    public interface RateCallback {
        /** 美元兑人民币；<=0 表示两路接口都没取到 */
        void onRate(float rate);
    }

    /** 是不是黄金：沪金（元/克）/ 伦敦金 / 纽约金（均美元/盎司）；白银不算 */
    public static boolean isGold(String source, String symbol) {
        return !goldCode(source, symbol).isEmpty();
    }

    /** 报价单位已经是「元/克」的黄金（沪金）；国际金是美元/盎司，要乘汇率再除盎司 */
    public static boolean isCnyGold(String source, String symbol) {
        return "AU0".equals(goldCode(source, symbol));
    }

    /** 黄金归一到 AU0 / XAU / GC，非黄金返回空串 */
        // 这几个源不可能出黄金：靠前缀猜只会把 AUDIOUSDT 之类误判成金
    private static String goldCode(String source, String symbol) {
        if (BINANCE.equals(source) || TENCENT.equals(source) || EAST.equals(source)
                || USD.equals(source) || CRUDE.equals(source) || BRENT.equals(source)
                || NG.equals(source)) {
            return "";
        }
        String text = symbol == null ? "" : symbol.trim();
        String upper = text.toUpperCase(Locale.US);
        String target = COMMODITY_ALIASES.get(text.toLowerCase(Locale.US));
            // au2412 / xauusd 这类带后缀的写法，按前缀落到对应品种（ag 开头是白银，不是金）
        if (target == null) {
            if (upper.startsWith("XAU")) target = "XAU";
            else if (upper.startsWith("GC")) target = "GC";
            else if (upper.startsWith("AU")) target = "AU0";
            else if (upper.startsWith("AG")) return "";
        // 代码说不清时信数据源：沪金源默认就是沪金
        }
        if (target == null && GOLD.equals(source)) target = "AU0";
        if (target == null && XAU.equals(source)) target = "XAU";
        if (target == null && GC.equals(source)) target = "GC";
        if (target == null) return "";
        return "AU0".equals(target) || "XAU".equals(target) || "GC".equals(target) ? target : "";
    }

    /**
     * 美元兑人民币：新浪外汇实时快照为主，欧洲央行参考汇率兜底（免密钥，日频工作日）。
     * 只用来把国际金的「美元/盎司」标注成「元/克」，取不到就回 0 —— 界面不显示该栏即可。
     */
    public static void loadUsdCny(final RateCallback cb) {
        float cached = sUsdCny;
        if (cached > 0f && System.currentTimeMillis() - sUsdCnyAt < FX_TTL_MS) {
            cb.onRate(cached);
            return;
        }
        loadUsdCnySina(cb);
    }

    private static void loadUsdCnySina(final RateCallback cb) {
        fetchText(SINA_SNAPSHOT + USDCNY_SINA_CODE, sinaHeaders(), body -> {
            float rate = parseSinaUsdCny(body);
            if (rate <= 0f) throw new IllegalArgumentException("外汇快照无有效汇率");
            cacheUsdCny(rate);
            cb.onRate(rate);
        }, () -> loadUsdCnyFrankfurter(cb), fxSink(() -> loadUsdCnyFrankfurter(cb)));
    }

    private static void loadUsdCnyFrankfurter(final RateCallback cb) {
        fetchText(FRANKFURTER + "latest?base=USD&symbols=CNY", headersFor(USD), body -> {
            float rate = parseFrankfurterCny(body);
            if (rate <= 0f) throw new IllegalArgumentException("汇率接口无数据");
            cacheUsdCny(rate);
            cb.onRate(rate);
        }, () -> cb.onRate(0f), fxSink(() -> cb.onRate(0f)));
    }

    /** request() 只按 retry / 解析异常走，StepCallback 里的 onError 基本不会被调到，留个兜底 */
    private static StepCallback fxSink(final Runnable fail) {
        return new StepCallback() {
            @Override
            public void onResult(List<Quote> quotes) {
            }

            @Override
            public void onError(String message) {
                fail.run();
            }
        };
    }

    private static void cacheUsdCny(float rate) {
        sUsdCny = rate;
        sUsdCnyAt = System.currentTimeMillis();
    }

    /** 新浪外汇快照: var hq_str_fx_susdcny="时间,开,昨收,…,最新价,…,日期"；只认人民币这个量级的数 */
    private static float parseSinaUsdCny(String text) {
        Matcher matcher = SNAPSHOT_BODY.matcher(text == null ? "" : text);
        if (!matcher.find()) return 0f;
        String[] parts = matcher.group(1).split(",");
        if (parts.length < 9) return 0f;
        float rate = (float) safe(parts[8]);
        return rate > 3f && rate < 15f ? rate : 0f;
    }

    /** 欧洲央行汇率: {"base":"USD","rates":{"CNY":6.70}} */
    private static float parseFrankfurterCny(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject rates = root.optJSONObject("rates");
        double cny = rates == null ? 0d : rates.optDouble("CNY", 0d);
        return cny > 3f && cny < 15f ? (float) cny : 0f;
    }
    // ===== 对外：标的搜索（名称 / 拼音 / 代码 -> 代码 + 中文名） =====
    /** 搜索命中的标的：code 可直接喂给 load()，name 用于主图标题 */
    public static final class Symbol {
        public final String code;
        public final String name;

        Symbol(String code, String name) {
            this.code = code;
            this.name = name;
        }

        @Override
        public String toString() {
            return name + "  " + code;
        }
    }

    public interface SearchCallback {
        void onResult(List<Symbol> items);

        void onError(String message);
    }

    /**
     * 按名称/拼音/代码查标的：腾讯智能框（v_hint，\\uXXXX 纯ASCII转义，不受GBK影响）为主，
     * 东财联想词兜底。回调在主线程。同时也用于「代码 -> 名称」反查（主图标题用）。
     */
    public static void searchSymbol(String keyword, SearchCallback cb) {
        final String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) {
            cb.onError("请输入名称或代码");
            return;
        }
        String url = TENCENT_SEARCH + "?q=" + Uri.encode(kw) + "&t=all";
        HttpsRequest.executeRequest(url, "GET", headersFor(TENCENT), null,
                new HttpsRequest.HttpsRequestCallback() {
                    @Override
                    public void onSuccess(int responseCode, String response,
                                          Map<String, String> respHeaders) {
                        List<Symbol> items = parseSmartbox(response);
                        if (!items.isEmpty()) {
                            cb.onResult(items);
                            return;
                        }
                        searchEastSuggest(kw, cb);
                    }

                    @Override
                    public void onFailure(Exception e) {
                        searchEastSuggest(kw, cb);
                    }
                });
    }

    /** 东财联想词（搜索备用，UTF-8 JSON） */
    private static void searchEastSuggest(String kw, SearchCallback cb) {
        String url = EAST_SEARCH + "?input=" + Uri.encode(kw)
                + "&type=14&token=D43BF722C8E33BDC906FB84D85E326E8&count=10";
        HttpsRequest.executeRequest(url, "GET", headersFor(EAST), null,
                new HttpsRequest.HttpsRequestCallback() {
                    @Override
                    public void onSuccess(int responseCode, String response,
                                          Map<String, String> respHeaders) {
                        try {
                            List<Symbol> items = parseEastSuggest(response);
                            if (items.isEmpty()) {
                                cb.onError("未找到匹配的标的");
                                return;
                            }
                            cb.onResult(items);
                        } catch (Exception e) {
                            cb.onError("搜索结果解析失败");
                        }
                    }

                    @Override
                    public void onFailure(Exception e) {
                        cb.onError("搜索失败：" + e.getMessage());
                    }
                });
    }

    /** 腾讯智能框：v_hint="市场~代码~名称~拼音~类型^…"，多条以 ^ 分隔 */
    private static List<Symbol> parseSmartbox(String body) {
        List<Symbol> items = new ArrayList<>();
        if (body == null) return items;
        Matcher matcher = Pattern.compile("v_hint=\"([^\"]*)\"").matcher(body);
        if (!matcher.find()) return items;
        String inner = unescapeUnicode(matcher.group(1));
        if (inner.isEmpty() || "N".equals(inner)) return items;
        for (String entry : inner.split("\\^")) {
            String[] parts = entry.split("~");
            if (parts.length < 3) continue;
            String market = parts[0].trim().toLowerCase(Locale.US);
            String code = parts[1].trim();
            String name = parts[2].trim();
            if (code.isEmpty() || name.isEmpty()) continue;
            if (market.startsWith("sh") || market.startsWith("sz") || market.startsWith("bj")
                    || market.startsWith("hk") || market.startsWith("us")) {
                items.add(new Symbol(market + code, name));
            }
        }
        return items;
    }

    /** 东财联想词：QuotationCodeTable.Data[] 内 QuoteID 形如 1.600519 */
    private static List<Symbol> parseEastSuggest(String body) throws Exception {
        List<Symbol> items = new ArrayList<>();
        JSONObject root = new JSONObject(body);
        JSONObject table = root.optJSONObject("QuotationCodeTable");
        JSONArray rows = table == null ? null : table.optJSONArray("Data");
        if (rows == null) return items;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String name = row.optString("Name", "").trim();
            String quoteId = row.optString("QuoteID", "").trim();
            if (name.isEmpty() || quoteId.isEmpty()) continue;
            String code = quoteId;
            if (quoteId.startsWith("1.")) code = "sh" + quoteId.substring(2);
            else if (quoteId.startsWith("0.")) code = "sz" + quoteId.substring(2);
            else if (quoteId.contains(".")) code = quoteId;
            items.add(new Symbol(code, name));
        }
        return items;
    }

    /** 把 "贵\u5dde" 这类转义还原成中文（腾讯搜索接口返回的是 ASCII 转义） */
    private static String unescapeUnicode(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 5 < text.length() && text.charAt(i + 1) == 'u') {
                try {
                    sb.append((char) Integer.parseInt(text.substring(i + 2, i + 6), 16));
                    i += 5;
                    continue;
                    // 不是合法转义，按原字符处理
                } catch (Exception ignored) {
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 商品/指数代码 -> 中文名（主图标题用，股票名称由搜索接口返回） */
    public static String aliasName(String code) {
        String upper = (code == null ? "" : code.trim().toUpperCase(Locale.US));
        switch (upper) {
            case "AU0":
                return "沪金主连";
            case "AG0":
                return "沪银主连";
            case "XAU":
                return "伦敦金现货";
            case "GC":
                return "纽约金 COMEX";
            case "CL":
                return "纽约原油 WTI";
            case "OIL":
                return "布伦特原油";
            case "NG":
                return "美国天然气";
            case "UDI":
                return "美元指数";
            default:
                return "";
        }
    }

    /** 输入的文本是否需要走「名称搜索」（含中文、或拼音/英文且不是已知代码写法） */
    public static boolean needsSearch(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) return false;
        if (COMMODITY_ALIASES.containsKey(value.toLowerCase(Locale.US))) return false;
        for (Pattern pattern : PREFIX_PATTERNS) {
            if (pattern.matcher(value).find()) return false;
        }
        if (DOMESTIC.matcher(value).find()) return false;
        if (CRYPTO.matcher(value.toUpperCase(Locale.US)).matches()) return false;
        return true;
    }

    /** auto 模式按标的形态挑源（脚本 candidate_sources）；合并类目展开成类目内尝试顺序 */
    private static List<String> candidates(String source, String symbol) {
        if (source != null && !AUTO.equals(source)) {
            List<String> category = CATEGORY_ORDER.get(source);
            if (category != null) return category;
            if (Arrays.asList(SOURCES).contains(source)) return Collections.singletonList(source);
            return Collections.singletonList(AUTO);
        }
        String text = symbol == null ? "" : symbol.trim();
        if (!text.isEmpty()) {
            String target = COMMODITY_ALIASES.get(text.toLowerCase(Locale.US));
            if (target != null) {
                List<String> order = SYMBOL_SOURCE_ORDER.get(target);
                return order != null ? order : Arrays.asList(GOLD, XAU, GC);
            }
            for (int i = 0; i < PREFIX_PATTERNS.size(); i++) {
                if (PREFIX_PATTERNS.get(i).matcher(text).find()) return PREFIX_SOURCES.get(i);
            }
            if (CRYPTO.matcher(text.toUpperCase(Locale.US)).matches()) return Collections.singletonList(BINANCE);
            if (DOMESTIC.matcher(text).find()) return Arrays.asList(TENCENT, EAST);
        }
        return AUTO_ORDER;
    }

    private static void step(Queue<String> pending, String symbol, String interval, int limit,
                             Callback callback, List<String> errors) {
        if (pending.isEmpty()) {
            callback.onFailed(errors.isEmpty() ? "未知错误" : join(errors));
            return;
        }
        String name = pending.poll();
        String norm = normalizeInterval(interval);
            // 与脚本一致：周期不支持属于参数问题，auto 也不靠回退掩盖
        if (!supports(name, norm)) {
            callback.onFailed(name + " 不支持周期 " + norm
                    + "，可用周期: " + join(Arrays.asList(intervals(name))));
            return;
        }
        final String code = normalizeSymbol(name, symbol);
        loadOne(name, code, norm, limit, new StepCallback() {
            @Override
                // 出货前统一清洗一次，脏K线在这里就被丢掉，不往调用方传
            public void onResult(List<Quote> quotes) {
                List<Quote> tail = tail(dropFuturePoints(sanitize(quotes)), limit);
                if (tail.isEmpty()) {
                    errors.add(name + ": 无K线数据");
                    step(pending, symbol, interval, limit, callback, errors);
                    return;
                }
                callback.onLoaded(name, code, tail);
            }

            @Override
            public void onError(String message) {
                errors.add(name + ": " + message);
                step(pending, symbol, interval, limit, callback, errors);
            }
        });
    }

    private static boolean supports(String source, String interval) {
        String[] list = intervals(source);
        return Arrays.asList(list).contains(interval);
    }

    /** 分派到各数据源加载器（脚本 SOURCE_LOADERS） */
    private static void loadOne(String name, String code, String interval, int limit, StepCallback cb) {
        try {
            if (SINA_FUTURES.containsKey(name)) {
                loadSinaFutures(name, code, interval, cb);
                return;
            }
            if (GOLD.equals(name)) {
                loadSinaInner(code, interval, cb);
                return;
            }
            if (USD.equals(name)) {
                loadUsdIndex(interval, cb);
                return;
            }
            // 季/年线：月线到手后按季度/年度合并成目标周期
            List<String> urls = buildUrls(name, code, interval, limit);
            final boolean composed = isComposedInterval(interval);
            StepCallback sink = composed ? new StepCallback() {
                @Override
                public void onResult(List<Quote> quotes) {
                    cb.onResult(resample(quotes, interval));
                }

                @Override
                public void onError(String message) {
                    cb.onError(message);
                }
            } : cb;
            fetchAny(new ArrayDeque<>(urls), headersFor(name),
                    body -> parseKline(name, code, composed ? "1M" : interval, body), sink);
        } catch (Exception e) {
            cb.onError(String.valueOf(e.getMessage()));
        }
    }

    /** 沪金/沪银：日线 getDailyKLine；分钟线 getFewMinLine，均为真实OHLC */
    private static void loadSinaInner(String code, String interval, StepCallback cb) {
        // 新浪只有日线与分钟线：季/年线取日线回来自己合并
        final boolean resampled = isComposedInterval(interval)
                || "1w".equals(interval) || "1M".equals(interval);
        boolean daily = "1d".equals(interval) || resampled;
        String method = daily ? "getDailyKLine" : "getFewMinLine";
        String url = SINA_INNER + code + "/InnerFuturesNewService." + method + "?symbol=" + code;
        if (!daily) {
            Integer step = MINUTE_STEP.get(interval);
            url += "&type=" + (step == null ? 5 : step);
        }
        StepCallback sink = resampled ? new StepCallback() {
            @Override
            public void onResult(List<Quote> quotes) {
                cb.onResult(resample(quotes, interval));
            }

            @Override
            public void onError(String message) {
                cb.onError(message);
            }
        } : cb;
        fetchAny(new ArrayDeque<>(Collections.singletonList(url)), sinaHeaders(),
                body -> parseSinaInner(new JSONArray(parseJsonp(body)), code), sink);
    }

    /** 新浪国际期货（黄金/原油/天然气）：日线真实OHLC；分钟线用当日分时线 + 实时快照聚合 */
    private static void loadSinaFutures(String name, String code, String interval, StepCallback cb) {
        String[] conf = SINA_FUTURES.get(name);
        if (conf == null) {
            cb.onError("未知数据源 " + name);
            return;
        }
        final boolean resampled = isComposedInterval(interval)
                || "1w".equals(interval) || "1M".equals(interval);
        if ("1d".equals(interval) || resampled) {
            String url = SINA_GLOBAL + code
                    + "/GlobalFuturesService.getGlobalFuturesDailyKLine?symbol=" + code;
            StepCallback sink = resampled ? new StepCallback() {
                @Override
                public void onResult(List<Quote> quotes) {
                    cb.onResult(resample(quotes, interval));
                }

                @Override
                public void onError(String message) {
                    cb.onError(message);
                }
            } : cb;
            fetchAny(new ArrayDeque<>(Collections.singletonList(url)), sinaHeaders(),
                    body -> parseSinaGlobal(new JSONArray(parseJsonp(body)), code), sink);
            return;
        // 当日分时线：一次拿到全天每分钟价格，无需从启动开始慢慢累积
        }
        String url = SINA_GLOBAL + code + "/GlobalFuturesService.getGlobalFuturesMinLine?symbol=" + code;
        Integer stepValue = MINUTE_STEP.get(interval);
        final int step = stepValue == null ? 5 : stepValue;
        fetchText(url, sinaHeaders(), body -> {
            // 再补一笔最新快照，让最后一根K线跟到最新价
            List<Tick> ticks = parseSinaMinline(parseJsonp(body), code);
            fetchText(SINA_SNAPSHOT + conf[1], sinaHeaders(), snapBody -> {
                Tick tick = parseSinaSnapshot(snapBody);
                if (tick != null) ticks.add(tick);
                if (ticks.isEmpty()) throw new IllegalArgumentException(conf[1] + " 暂无有效价格");
                cb.onResult(aggregateSnapshot(name, ticks, step, conf[1]));
            }, cb);
        }, cb);
    }

    /**
     * 美元指数：多路回退，任一路通就能出图。
     *  - 分钟线：东财分时(最多5个交易日) -> 新浪外汇实时快照（东财域名常不可达）
     *  - 日线及以上：欧洲央行参考汇率按 ICE 权重反算（ICE 官方日线无免费源）
     */
    private static void loadUsdIndex(String interval, StepCallback cb) {
        Integer stepValue = MINUTE_STEP.get(interval);
        if (stepValue == null) {
            loadUsdIndexDaily(interval, cb);
            return;
        }
        final int step = stepValue;
        int days = "1m".equals(interval) ? 1 : 5;   // 1分钟只看当日，其它周期多取几天凑根数
        String url = EAST_TRENDS
                + "?secid=" + USD_TRENDS_SECID
                + "&fields1=f1,f2,f3,f4"
                + "&fields2=f51,f52,f53,f54,f55,f56"
                + "&iscr=0&ndays=" + days;
        fetchText(url, headersFor(EAST), body -> {
            List<Tick> ticks = parseEastTrends(body, USD_TRENDS_SECID);
            cb.onResult(aggregateSnapshot(USD, ticks, step, "美元指数"));
        }, () -> loadSinaUsdSnapshot(step, cb), cb);
    }

    /** 新浪外汇快照：美元指数只有一笔实时价，仅够凑出当前这根K线（东财不可用时的兜底） */
    private static void loadSinaUsdSnapshot(int step, StepCallback cb) {
        fetchText(SINA_SNAPSHOT + USD_SINA_CODE, sinaHeaders(), body -> {
            Tick tick = parseSinaForexSnapshot(body);
            if (tick == null) throw new IllegalArgumentException(USD_SINA_CODE + " 暂无有效价格");
            List<Tick> ticks = new ArrayList<>();
            ticks.add(tick);
            cb.onResult(aggregateSnapshot(USD, ticks, step, "美元指数"));
        }, () -> cb.onError("美元指数各接口均不可用"), cb);
    }

    /** 美元指数日线：由欧洲央行汇率反算（免密钥接口，仅有日频工作日数据） */
    private static void loadUsdIndexDaily(String interval, StepCallback cb) {
        String url = FRANKFURTER + "2015-01-01..?base=USD&symbols=" + USDX_CURRENCIES;
        fetchText(url, headersFor(USD), body -> {
            List<Quote> daily = parseFrankfurterUsdx(body);
            if (daily.isEmpty()) throw new IllegalArgumentException("汇率接口无数据");
            cb.onResult(resample(daily, interval));
        }, () -> cb.onError("美元指数日线接口不可用"), cb);
    }

        // 季线/年线：各源都没有现成接口，统一先取月线，再由 resample() 合并成季度/年度
    private static List<String> buildUrls(String name, String code, String interval, int limit) {
        boolean composed = isComposedInterval(interval);
        String request = composed ? "1M" : interval;
        int rows = requestLimit(limit, name);
        if (composed) {
            Integer max = SINGLE_REQUEST_MAX.get(name);
            int factor = "1Y".equals(interval) ? 12 : 3;   // 一年 12 个月，一季 3 个月
            rows = Math.min(max == null ? 640 : max, Math.max(rows, 120) * factor);
        }
        if (TENCENT.equals(name)) {
            String minuteKey = TENCENT_MINUTE_KEY.get(request);
            if (minuteKey != null) {
                return Arrays.asList(
                        TENCENT_MINUTE + "?param=" + code + "," + minuteKey + ",," + rows,
                        TENCENT_MINUTE_MIRROR + "?param=" + code + "," + minuteKey + ",," + rows);
            }
            String dailyKey = TENCENT_DAILY_KEY.get(request);
            if (dailyKey == null) dailyKey = "day";
            String param = "?param=" + code + "," + dailyKey + ",,," + rows + ",qfq";
            return Arrays.asList(TENCENT_KLINE + param, TENCENT_KLINE_MIRROR + param);
        }
        if (EAST.equals(name)) {
            // fields2 须按 f51..f61 整段取，返回 CSV 才对得上列序
            Integer klt = EAST_KLT.get(request);
            String query = "?secid=" + code
                    + "&fields1=f1,f2,f3,f4,f5,f6"
                    + "&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"
                    + "&klt=" + (klt == null ? 101 : klt)
                    + "&fqt=1&beg=19900101&end=20500101&lmt=" + rows;
            return Collections.singletonList(EAST_KLINE + query);
        }
        String bar = BINANCE_BAR.get(request);
        String query = "?symbol=" + code + "&interval=" + (bar == null ? request : bar)
                + "&limit=" + Math.min(rows, 1000);
        return Arrays.asList(BINANCE_KLINE + query, BINANCE_KLINE_MIRROR + query);
    }

    /** 季线/年线：没有原生接口，需要拿更细粒度的数据自己合并 */
    private static boolean isComposedInterval(String interval) {
        return "1Q".equals(interval) || "1Y".equals(interval);
    }

    private static HashMap<String, String> headersFor(String name) {
        HashMap<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Device2Device-matkline/1.0");
        if (TENCENT.equals(name)) headers.put("Referer", "https://gu.qq.com/");
        return headers;
    }

    private static HashMap<String, String> sinaHeaders() {
        HashMap<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Device2Device-matkline/1.0");
        headers.put("Referer", "https://finance.sina.com.cn");
        return headers;
    }
    // ===== HTTP：主/镜像地址依次尝试 =====
    private static void fetchAny(Queue<String> urls, HashMap<String, String> headers,
                                 Parser parser, StepCallback cb) {
        if (urls.isEmpty()) {
            cb.onError("接口地址不可用");
            return;
        }
        String url = urls.poll();
        request(url, headers, new TextConsumer() {
            @Override
            public void accept(String body) throws Exception {
                cb.onResult(parser.parse(body));
            }
        }, () -> fetchAny(urls, headers, parser, cb), cb);
    }

    private static void fetchText(String url, HashMap<String, String> headers,
                                  TextConsumer consumer, StepCallback cb) {
        request(url, headers, consumer, () -> cb.onError("请求失败"), cb);
    }

    /** 带回退的取数：请求失败或解析失败都走 retry（用于多源兜底） */
    private static void fetchText(String url, HashMap<String, String> headers,
                                  TextConsumer consumer, Runnable retry, StepCallback cb) {
        request(url, headers, consumer, retry, cb);
    }

    private static void request(String url, HashMap<String, String> headers, TextConsumer consumer,
                                Runnable retry, StepCallback cb) {
        HttpsRequest.executeRequest(url, "GET", headers, null, new HttpsRequest.HttpsRequestCallback() {
            @Override
            public void onSuccess(int responseCode, String response, Map<String, String> respHeaders) {
                try {
                    consumer.accept(response);
                } catch (Exception e) {
                    Log.w(TAG, "解析失败 " + url + " -> " + e.getMessage());
                    retry.run();
                }
            }

            @Override
            public void onFailure(Exception e) {
                retry.run();
            }
        });
    }

    /** 与 {@link #request} 同样的回退套路，只是正文按 GBK 解（腾讯 / 新浪那几条老接口） */
    private static void requestGbk(String url, HashMap<String, String> headers, TextConsumer consumer,
                                   Runnable retry) {
        HttpsRequest.executeRequest(url, "GET", headers, null, "GBK",
                new HttpsRequest.HttpsRequestCallback() {
                    @Override
                    public void onSuccess(int responseCode, String response,
                                          java.util.Map<String, String> respHeaders) {
                        try {
                            consumer.accept(response);
                        } catch (Exception e) {
                            Log.w(TAG, "解析失败 " + url + " -> " + e.getMessage());
                            retry.run();
                        }
                    }

                    @Override
                    public void onFailure(Exception e) {
                        retry.run();
                    }
                });
    }
    // ===== 解析器：各接口 -> 统一结构 =====
    private static List<Quote> parseKline(String name, String code, String interval, String body)
            throws Exception {
        if (TENCENT.equals(name)) return parseTencent(body, code, interval);
        if (EAST.equals(name)) return parseEast(body);
        return parseBinance(body);
    }

    /** 腾讯: data[code]['qfqday'|'m5']，每行 [时间, 开, 收, 高, 低, 量, ...] */
    private static List<Quote> parseTencent(String body, String code, String interval) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null || data.length() == 0) {
            throw new IllegalArgumentException("未返回行情数据(code可能不存在)");
        }
        JSONObject block = data.optJSONObject(code);
        if (block == null) {
            Iterator<String> keys = data.keys();
            if (!keys.hasNext()) throw new IllegalArgumentException("返回结构异常");
            block = data.optJSONObject(keys.next());
        }
        if (block == null) throw new IllegalArgumentException("返回结构异常");
        String minuteKey = TENCENT_MINUTE_KEY.get(interval);
        JSONArray rows;
        if (minuteKey != null) {
            rows = block.optJSONArray(minuteKey);
        } else {
            String dailyKey = TENCENT_DAILY_KEY.get(interval);
            if (dailyKey == null) dailyKey = "day";
            rows = block.optJSONArray("qfq" + dailyKey);
            if (rows == null) rows = block.optJSONArray(dailyKey);
        }
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("无该周期数据");

        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null || row.length() < 6) continue;
            float open = (float) row.optDouble(1, 0);
            float close = (float) row.optDouble(2, 0);
            float high = (float) row.optDouble(3, 0);
            float low = (float) row.optDouble(4, 0);
            // 腾讯无成交额列，退化为收盘价（脚本口径：该列仅展示用）
            float vol = (float) row.optDouble(5, 0);
            quotes.add(new Quote(tencentTime(row.optString(0, "")), open, high, low, close, vol, close));
        }
        return quotes;
    }

    /** 东财: data.klines = ["日期,开,收,高,低,量,额,振幅,涨跌幅,涨跌额,换手率"] */
    private static List<Quote> parseEast(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        JSONArray rows = data == null ? null : data.optJSONArray("klines");
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("无K线数据(代码可能不存在)");
        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            String[] parts = String.valueOf(rows.opt(i)).split(",");
            if (parts.length < 6) continue;
            quotes.add(new Quote(normalizeDay(parts[0]),
                    (float) safe(parts[1]), (float) safe(parts[3]), (float) safe(parts[4]),
                    (float) safe(parts[2]), (float) safe(parts[5]),
                    parts.length > 6 ? (float) safe(parts[6]) : (float) safe(parts[2]),
                    parts.length > 10 ? (float) safe(parts[10]) : 0f));
        }
        return quotes;
    }

    /** 币安: [[开仓时间, 开, 高, 低, 收, 量, ...], ...] */
    private static List<Quote> parseBinance(String body) throws Exception {
        JSONArray rows = new JSONArray(body);
        if (rows.length() == 0) throw new IllegalArgumentException("未返回K线数据");
        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null || row.length() < 6) continue;
            quotes.add(new Quote(millisTime(row.optLong(0, 0L)),
                    (float) row.optDouble(1, 0), (float) row.optDouble(2, 0),
                    (float) row.optDouble(3, 0), (float) row.optDouble(4, 0),
                    (float) row.optDouble(5, 0), row.length() > 7 ? (float) row.optDouble(7, 0) : 0f));
        }
        return quotes;
    }

    /** 新浪国内期货: [{'d','o','h','l','c','v','p'}, ...] */
    private static List<Quote> parseSinaInner(JSONArray rows, String code) throws Exception {
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("无K线数据(" + code + ")");
        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            float volume = (float) row.optDouble("v", 0);
            quotes.add(new Quote(normalizeDay(row.optString("d", "")),
                    (float) row.optDouble("o", 0), (float) row.optDouble("h", 0),
                    (float) row.optDouble("l", 0), (float) row.optDouble("c", 0),
                    volume, (float) row.optDouble("p", row.optDouble("c", 0))));
        }
        return quotes;
    }

    /** 新浪国际期货日线: [{'date','open','high','low','close','volume'}] */
    private static List<Quote> parseSinaGlobal(JSONArray rows, String code) throws Exception {
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("无K线数据(" + code + ")");
        List<Quote> quotes = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            float close = (float) row.optDouble("close", 0);
            quotes.add(new Quote(normalizeDay(row.optString("date", "")),
                    (float) row.optDouble("open", 0), (float) row.optDouble("high", 0),
                    (float) row.optDouble("low", 0), close,
                    (float) row.optDouble("volume", 0), close));
        }
        return quotes;
    }

    /** 剥离新浪 JSONP 外壳 var _XAU(...); */
    private static String parseJsonp(String text) throws Exception {
        Matcher matcher = JSONP_BODY.matcher(text.trim());
        if (!matcher.find()) throw new IllegalArgumentException("JSONP 响应格式异常");
        return matcher.group(1);
    }

    /** 快照: var hq_str_hf_XAU="最新价,...,时间,昨收,...,日期,名称"; */
    private static Tick parseSinaSnapshot(String text) {
        Matcher matcher = SNAPSHOT_BODY.matcher(text == null ? "" : text);
        if (!matcher.find()) return null;
        String[] parts = matcher.group(1).split(",");
        if (parts.length < 13) return null;
        float price = (float) safe(parts[0]);
        if (price <= 0) return null;
        String when = parts[12].trim() + " " + parts[6].trim();
        if (!looksLikeTime(when)) return null;
        return new Tick(when, price);
    }

    /** 国际金分时线: payload['minLine_1d'] -> (完整时间, 价格) */
    private static List<Tick> parseSinaMinline(String json, String code) throws Exception {
        JSONObject payload = new JSONObject(json);
        JSONArray rows = payload.optJSONArray("minLine_1d");
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("分时接口无数据(" + code + ")");
        List<Tick> ticks = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null) continue;
            String when;
            double price;
            if (row.length() >= 10) {
                when = row.optString(9, "");
                price = row.optDouble(5, 0);
            } else if (row.length() >= 6) {
                when = row.optString(5, "");
                price = row.optDouble(1, 0);
            } else {
                continue;
            }
            if (price > 0 && looksLikeTime(when)) ticks.add(new Tick(when.trim(), (float) price));
        }
        return ticks;
    }

    /** 东财分时(1分钟)：data['trends'] 每行为 "时间,开,收,高,低,量,额,均价"，只有最新价可用 */
    private static List<Tick> parseEastTrends(String body, String code) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        JSONArray rows = data == null ? null : data.optJSONArray("trends");
        if (rows == null || rows.length() == 0) throw new IllegalArgumentException("分时接口无数据(" + code + ")");
        List<Tick> ticks = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            String[] parts = String.valueOf(rows.opt(i)).split(",");
            if (parts.length < 3) continue;
            float price = (float) safe(parts[2]);
            if (price > 0) ticks.add(new Tick(parts[0].trim().substring(0, Math.min(16, parts[0].trim().length())) + ":00", price));
        }
        if (ticks.isEmpty()) throw new IllegalArgumentException("分时接口无有效价格(" + code + ")");
        return ticks;
    }

    /** 新浪外汇快照: var hq_str_DINIW="时间,开,昨收,...,最高,最低,最新价,名称,日期"，只取最新价 */
    private static Tick parseSinaForexSnapshot(String text) {
        Matcher matcher = SNAPSHOT_BODY.matcher(text == null ? "" : text);
        if (!matcher.find()) return null;
        String[] parts = matcher.group(1).split(",");
        if (parts.length < 11) return null;
        float price = (float) safe(parts[8]);
        if (price <= 0) return null;
        String when = parts[10].trim() + " " + parts[0].trim();
        if (!looksLikeTime(when)) return null;
        return new Tick(when, price);
    }

    /** 欧洲央行汇率时序: rates = {"2026-09-18": {"EUR":0.87, "JPY":157.8, ...}, ...} */
    private static List<Quote> parseFrankfurterUsdx(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject rates = root.optJSONObject("rates");
        if (rates == null || rates.length() == 0) throw new IllegalArgumentException("汇率接口无数据");
        List<String> days = new ArrayList<>();
        Iterator<String> keys = rates.keys();
        while (keys.hasNext()) days.add(keys.next());
        Collections.sort(days);
        List<Quote> quotes = new ArrayList<>(days.size());
        float previousClose = 0f;
        for (String day : days) {
            JSONObject row = rates.optJSONObject(day);
            if (row == null) continue;
            float usdx = usdxFromRates(row);
            if (usdx <= 0) continue;
            // 汇率源只有收盘价一个值，四价同值（与脚本对无OHLC源的处理一致）
            float open = previousClose > 0f ? previousClose : usdx;
            float high = Math.max(open, usdx);
            float low = Math.min(open, usdx);
            quotes.add(new Quote(day + " 00:00:00", open, high, low, usdx, 0f, usdx));
            previousClose = usdx;
        }
        if (quotes.isEmpty()) throw new IllegalArgumentException("汇率数据不完整");
        return quotes;
    }

    /** ICE 官方公式：50.14348112 × EURUSD^-0.576 × USDJPY^0.136 × GBPUSD^-0.119 × USDCAD^0.091 × USDSEK^0.042 × USDCHF^0.036 */
    private static float usdxFromRates(JSONObject row) {
        double eur = row.optDouble("EUR", 0);
        double jpy = row.optDouble("JPY", 0);
        double gbp = row.optDouble("GBP", 0);
        double cad = row.optDouble("CAD", 0);
        double sek = row.optDouble("SEK", 0);
        double chf = row.optDouble("CHF", 0);
        if (eur <= 0 || jpy <= 0 || gbp <= 0 || cad <= 0 || sek <= 0 || chf <= 0) return 0f;
        double value = USDX_BASE
                * Math.pow(1.0 / eur, -0.576)
                * Math.pow(jpy, 0.136)
                * Math.pow(1.0 / gbp, -0.119)
                * Math.pow(cad, 0.091)
                * Math.pow(sek, 0.042)
                * Math.pow(chf, 0.036);
        return (float) value;
    }

    /**
     * 由更细粒度的数据合并出周/月/季/年线：开取首根、收取末根、高低取区间极值。
     * 汇率源只有日频，周/月线自行合并；季线/年线各源都没有现成接口，
     * 腾讯/东财/币安走「月线 -> 季/年」，其余源走「日线 -> 季/年」。
     */
    private static List<Quote> resample(List<Quote> quotes, String interval) {
        boolean weekly = "1w".equals(interval);
        boolean monthly = "1M".equals(interval);
        boolean quarterly = "1Q".equals(interval);
        boolean yearly = "1Y".equals(interval);
        if (!weekly && !monthly && !quarterly && !yearly) return quotes;
        LinkedHashMap<String, float[]> bars = new LinkedHashMap<>();
        LinkedHashMap<String, String> stamps = new LinkedHashMap<>();
        for (Quote quote : quotes) {
            String key;
            if (monthly) key = quote.time.substring(0, Math.min(7, quote.time.length()));
            else if (quarterly) key = quarterKey(quote.time);
            else if (yearly) key = yearKey(quote.time);
            else key = weekKey(quote.time);
            float[] bar = bars.get(key);
            // bar[4]=累计量, bar[5]=累计额, bar[6]=累计换手率
            if (bar == null) {
                bars.put(key, new float[]{quote.open, quote.high, quote.low, quote.close,
                        quote.volume, quote.amount, quote.turnoverRate});
            } else {
                if (quote.high > bar[1]) bar[1] = quote.high;
                if (quote.low < bar[2]) bar[2] = quote.low;
                bar[3] = quote.close;
                bar[4] += quote.volume;
                bar[5] += quote.amount;
                bar[6] += quote.turnoverRate;
            }
            stamps.put(key, quote.time);
        }
        List<Quote> out = new ArrayList<>(bars.size());
        for (Map.Entry<String, float[]> entry : bars.entrySet()) {
            float[] bar = entry.getValue();
            out.add(new Quote(stamps.get(entry.getKey()), bar[0], bar[1], bar[2], bar[3],
                    bar[4], bar[5], bar[6]));
        }
        return out;
    }

    /** 季线分组键：2024-Q1（按自然季度，1-3 月为 Q1） */
    private static String quarterKey(String time) {
        if (time == null || time.length() < 7) return time == null ? "" : time;
        int year = toInt(time.substring(0, 4), 0);
        int month = toInt(time.substring(5, 7), 1);
        return year + "-Q" + ((Math.max(1, Math.min(12, month)) - 1) / 3 + 1);
    }

    /** 年线分组键：2024 */
    private static String yearKey(String time) {
        return time == null ? "" : time.substring(0, Math.min(4, time.length()));
    }

    private static int toInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String weekKey(String time) {
        try {
            Calendar calendar = Calendar.getInstance();
            calendar.setTime(new SimpleDateFormat(FULL_FMT, Locale.US).parse(time));
            return calendar.get(Calendar.YEAR) + "-" + calendar.get(Calendar.WEEK_OF_YEAR);
        } catch (Exception e) {
            return time.length() >= 10 ? time.substring(0, 10) : time;
        }
    }

    private static boolean looksLikeTime(String when) {
        return when != null && when.length() >= 16
                && when.charAt(4) == '-' && when.charAt(7) == '-';
    }

    /** 分时/快照聚合器，按源保留（脚本 AGGREGATORS）：刷新时逐笔累积出分钟K线 */
    private static final Map<String, MinuteAggregator> AGGREGATORS = new HashMap<>();

    /**
     * 聚合器的最长空窗期，超过就丢弃重建。
     *
     * 它是静态的（跨多次取数累积同一交易日的分钟K线），但行情页关掉之后它还在：
     * 隔天再进来，上次累积的K线会和这次的数据按时间混排在同一张图上，
     * 多出一段不属于当日的K线。这里给一个远大于 15 秒自动刷新间隔的窗口，正常累积不受影响。
     */
    private static final long AGGREGATOR_IDLE_MS = 20 * 60 * 1000L;

    /** 把分时/快照价格按 step 分钟聚合成K线（该品类没有分钟K线接口） */
        // 行情页和桌面小部件可能同时调到这里，这张静态表的所有读写都要串行
    private static List<Quote> aggregateSnapshot(String source, List<Tick> ticks, int step, String name) {
        synchronized (AGGREGATORS) {
            // key 必须带上 step：只按 source 存时，1m / 5m / 15m 会共用同一个聚合器，
            // 切周期后新旧两个步长的时间戳混在一起，图上就出现串周期的点
            long now = System.currentTimeMillis();
            String key = source + "|" + step;
            MinuteAggregator aggregator = AGGREGATORS.get(key);
            if (aggregator == null || aggregator.expired(now)) {
                aggregator = new MinuteAggregator(1000, now);
                AGGREGATORS.put(key, aggregator);
            }
            for (Tick tick : ticks) {
                aggregator.push(floorMinute(tick.time, step), tick.price);
            }
            if (aggregator.isEmpty()) throw new IllegalArgumentException(name + " 暂无有效价格");
            return aggregator.quotes();
        }
    }

    /** 单根K线内部结构 [开, 高, 低, 收]；超过 maxBars 时丢掉最早的（脚本 MinuteAggregator） */
    private static final class MinuteAggregator {
        private final LinkedHashMap<String, float[]> bars = new LinkedHashMap<>();
        private final int maxBars;
        private volatile long lastPushAt;

        MinuteAggregator(int maxBars, long now) {
            this.maxBars = maxBars;
            this.lastPushAt = now;
        }

        /** 长时间没有新的分时数据进来：多半是隔次 / 隔天会话，重开一个 */
        boolean expired(long now) {
            return now - lastPushAt > AGGREGATOR_IDLE_MS;
        }

        void push(String when, float price) {
            if (price <= 0) return;
            lastPushAt = System.currentTimeMillis();
            float[] bar = bars.get(when);
            if (bar == null) {
                bars.put(when, new float[]{price, price, price, price});
                if (bars.size() > maxBars) {
                    Iterator<String> it = bars.keySet().iterator();
                    it.next();
                    it.remove();
                }
                return;
            }
            if (price > bar[1]) bar[1] = price;
            if (price < bar[2]) bar[2] = price;
            bar[3] = price;
        }

        boolean isEmpty() {
            return bars.isEmpty();
        }

        /** 输出按时间升序的K线（分时聚合无成交量，脚本同口径） */
        List<Quote> quotes() {
            List<String> keys = new ArrayList<>(bars.keySet());
            Collections.sort(keys);
            List<Quote> out = new ArrayList<>(keys.size());
            for (String key : keys) {
                float[] bar = bars.get(key);
                out.add(new Quote(key, bar[0], bar[1], bar[2], bar[3], 0f, bar[3]));
            }
            return out;
        }
    }

    /** 把 'YYYY-MM-DD HH:MM:SS' 向下取整到 step 分钟 */
    private static String floorMinute(String when, int step) {
        String text = when.trim();
        try {
            Date date = new SimpleDateFormat(FULL_FMT, Locale.US).parse(text.substring(0, 19));
            Calendar calendar = Calendar.getInstance();
            calendar.setTime(date);
            calendar.set(Calendar.MINUTE, calendar.get(Calendar.MINUTE) / step * step);
            calendar.set(Calendar.SECOND, 0);
            calendar.set(Calendar.MILLISECOND, 0);
            return new SimpleDateFormat(FULL_FMT, Locale.US).format(calendar.getTime());
        } catch (Exception e) {
            return text.length() >= 16 ? text.substring(0, 16) + ":00" : text;
        }
    }

    private static final class Tick {
        final String time;
        final float price;

        Tick(String time, float price) {
            this.time = time;
            this.price = price;
        }
    }
    // ===== 标的与时间归一化 =====
    /** 周期写法归一化（day/d/week/hour...） */
    public static String normalizeInterval(String interval) {
        String text = (interval == null ? "" : interval).trim();
        if (text.isEmpty()) return "1d";
        String alias = INTERVAL_ALIAS.get(text.toLowerCase(Locale.US));
        if (alias != null) return alias;
        if (text.length() > 1) {   // 月/季/年的大写尾缀要保住（1M / 1Q / 1Y）
            char last = text.charAt(text.length() - 1);
            if (last == 'M' || last == 'Q' || last == 'Y') {
                return text.substring(0, text.length() - 1) + last;
            }
        }
        return text.toLowerCase(Locale.US);
    }

    private static String normalizeSymbol(String name, String symbol) {
        String text = symbol == null ? "" : symbol.trim();
        if (text.isEmpty()) return defaultSymbol(name);
        if (COMMODITY_SOURCES.contains(name)) {
            String alias = COMMODITY_ALIASES.get(text.toLowerCase(Locale.US));
            return alias != null ? alias : text.toUpperCase(Locale.US);
        }
        if (EAST.equals(name)) return eastmoneySecid(text);
        if (BINANCE.equals(name)) {
            return text.toUpperCase(Locale.US).replace("-", "").replace("/", "");
        }
        return tencentCode(text);
    }

    /** 把 600519 / sh600519 统一成腾讯的 前缀+代码 */
    static String tencentCode(String symbol) {
        String text = symbol.trim().toLowerCase(Locale.US);
        if (text.startsWith("sh") || text.startsWith("sz") || text.startsWith("bj")
                || text.startsWith("nf_") || text.startsWith("hf_")) {
            return text;
        }
        String digits = digitsOf(text);
        if (digits.length() == 6) {
            char first = digits.charAt(0);
            if (first == '6' || first == '9') return "sh" + digits;
            if (first == '0' || first == '3') return "sz" + digits;
            if (first == '4' || first == '8') return "bj" + digits;
            return "sh" + digits;
        }
        return text;
    }

    /** 把 600519 / sh600519 统一成东财的 市场.代码（1=沪，0=深） */
    static String eastmoneySecid(String symbol) {
        String text = symbol.trim();
        String low = text.toLowerCase(Locale.US);
        if (text.contains(".") && (low.startsWith("0.") || low.startsWith("1."))) return text;
        String digits = digitsOf(low);
        if (digits.length() == 6) {
            char first = digits.charAt(0);
            String market = (first == '6' || first == '9' || low.startsWith("sh")) ? "1" : "0";
            return market + "." + digits;
        }
        return text;
    }

    private static String digitsOf(String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    /** 腾讯时间：分钟线 'YYYYMMDDHHMM'，日线及以上 'YYYY-MM-DD' */
    private static String tencentTime(String raw) {
        String text = raw.trim();
        if (text.length() >= 12) {
            try {
                Date date = TENCENT_MINUTE_FMT.parse(text.substring(0, 12));
                return new SimpleDateFormat(FULL_FMT, Locale.US).format(date);
            } catch (Exception ignored) {
                return text;
            }
        }
        String day = text.replace('/', '-');
        if (day.length() > 10) day = day.substring(0, 10);
        return day + " 00:00:00";
    }

    /** 东财/新浪的日期串补齐成 YYYY-MM-DD HH:MM:SS */
    private static String normalizeDay(String raw) {
        String text = raw.trim().replace('/', '-');
        if (text.length() <= 10) return text + " 00:00:00";
        if (text.length() == 16) return text + ":00";
        return text;
    }

    /** 毫秒时间戳 -> YYYY-MM-DD HH:MM:SS */
    private static String millisTime(long stamp) {
        long value = stamp > 1e11 ? stamp : stamp * 1000L;
        return new SimpleDateFormat(FULL_FMT, Locale.US).format(new Date(value));
    }

    private static double safe(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (Exception e) {
            return 0.0;
        }
    }

    /** limit<=0 表示不限条数，此时退回该数据源单次请求上限（脚本 request_limit） */
    private static int requestLimit(int limit, String source) {
        if (limit > 0) return limit;
        Integer max = SINGLE_REQUEST_MAX.get(source);
        return max == null ? 640 : max;
    }

    /** 时间容忍：超过当前时刻 24 小时的K线视为脏数据（脚本 FUTURE_TOLERANCE_HOURS） */
    private static final long FUTURE_TOLERANCE_MS = 24 * 60 * 60 * 1000L;

    /**
     * 丢掉时间明显超前于当前时刻的K线（脚本 drop_future_points）。
     * 新浪国内期货分钟线末端偶尔混入「下一交易日」的占位行，会造成图上多出一根未来K线。
     * 日期无法解析时一律保留。
     */
    private static List<Quote> dropFuturePoints(List<Quote> quotes) {
        if (quotes == null || quotes.isEmpty()) return quotes;
        long horizon = System.currentTimeMillis() + FUTURE_TOLERANCE_MS;
        List<Quote> kept = new ArrayList<>(quotes.size());
        for (Quote quote : quotes) {
            Long stamp = parseStamp(quote.time);
            if (stamp == null || stamp <= horizon) kept.add(quote);
        }
        return kept.size() == quotes.size() ? quotes : kept;
    }

    /**
     * 丢掉不该出现在图上的K线。
     *
     * 各解析器遇到 "-" / null / 非数字一律兜成 0，于是接口某一字段缺失时会产出一根
     * 四价全 0 的合法 Quote：不报错、不丢行，但会把价格轴拉伸到 0。这里在出货前统一滤掉，
     * 同时也挡住 NaN / Infinity（超大数值转 float 上溢）。
     * 只判"四价全 0"，不判 "<=0"——2020 年那种真实负油价不能被误伤。
     */
    private static List<Quote> sanitize(List<Quote> quotes) {
        List<Quote> out = new ArrayList<>();
        if (quotes == null) return out;
        for (Quote q : quotes) {
            if (q == null || q.time == null) continue;
            if (!isFinite(q.open) || !isFinite(q.high) || !isFinite(q.low) || !isFinite(q.close)) continue;
            if (q.open == 0f && q.high == 0f && q.low == 0f && q.close == 0f) continue;
            out.add(q);
        }
        return out.size() == quotes.size() ? quotes : out;
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** 'YYYY-MM-DD HH:MM:SS' -> 毫秒；解析失败返回 null（日线等无时间的日期串） */
    private static Long parseStamp(String time) {
        if (time == null || time.length() < 19) return null;
        try {
            return new SimpleDateFormat(FULL_FMT, Locale.US).parse(time.substring(0, 19)).getTime();
        } catch (Exception e) {
            return null;
        }
    }

    /** 只保留最后 limit 根K线（limit<=0 表示不限） */
    private static List<Quote> tail(List<Quote> quotes, int limit) {
        if (limit > 0 && quotes.size() > limit) {
            return new ArrayList<>(quotes.subList(quotes.size() - limit, quotes.size()));
        }
        return quotes;
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (sb.length() > 0) sb.append("/");
            sb.append(item);
        }
        return sb.toString();
    }
}
