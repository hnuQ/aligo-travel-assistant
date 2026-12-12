package io.aligo.travel.context;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 槽位抽取：从用户 query 中提取出/到达城市与日期。
 *
 * <p>对应文章"商旅应用场景：意图识别、日期时间转化"。工程化规则抽取与
 * 意图识别的配合，正是"快慢车道"里规则引擎擅长的事：固定套路的话直接命中。
 */
public final class SlotExtractor {

    private SlotExtractor() {
    }

    private static final List<String> CITIES = List.of(
            "北京", "上海", "广州", "深圳", "杭州", "成都", "重庆", "西安", "武汉", "南京",
            "苏州", "厦门", "青岛", "大连", "昆明", "贵阳", "拉萨", "乌鲁木齐", "哈尔滨", "长沙",
            "合肥", "郑州", "天津", "宁波", "无锡", "福州", "济南", "太原", "石家庄", "海口",
            "南宁", "兰州", "西宁", "银川", "呼和浩特", "沈阳", "长春", "南昌", "佛山", "东莞",
            "珠海", "惠州", "中山", "台州", "温州", "泉州", "常州", "徐州", "三亚", "丽江",
            "大理", "桂林", "黄山", "九江", "赣州", "洛阳", "唐山", "秦皇岛", "威海", "烟台");

    private static final String CITY_PATTERN = String.join("|", CITIES);
    private static final Pattern ROUTE_ARROW =
            Pattern.compile("(" + CITY_PATTERN + ")\\s*(?:到|去|→|->|往|飞)\\s*(" + CITY_PATTERN + ")");
    private static final Pattern DEPARTURE = Pattern.compile(
            "(?:沿用出发城市：|出发地(?:改为|改成|是|为|[:：])?|从)\\s*(" + CITY_PATTERN + ")|(" + CITY_PATTERN + ")出发");
    private static final Pattern DESTINATION = Pattern.compile("沿用目的地：\\s*(" + CITY_PATTERN + ")");
    private static final Pattern DATE_EXPLICIT = Pattern.compile("((?:19|20)\\d{2})[年\\-/](\\d{1,2})[月\\-/](\\d{1,2})日?");
    private static final Pattern DATE_MD = Pattern.compile("(\\d{1,2})月(\\d{1,2})日");

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 抽取槽位（缺失字段为 null）。 */
    public static Map<String, String> extract(String query, LocalDate today) {
        Map<String, String> slots = new LinkedHashMap<>();
        String dep = null;
        String dst = null;

        Matcher m = ROUTE_ARROW.matcher(query);
        if (m.find()) {
            dep = m.group(1);
            dst = m.group(2);
        } else {
            Matcher departure = DEPARTURE.matcher(query);
            if (departure.find()) {
                dep = departure.group(1) != null ? departure.group(1) : departure.group(2);
                query = departure.replaceFirst("");
            }
            Matcher recoveredDestination = DESTINATION.matcher(query);
            if (recoveredDestination.find()) {
                dst = recoveredDestination.group(1);
            } else {
                for (String city : CITIES) {
                    if (!query.contains(city)) {
                        continue;
                    }
                    if (dst == null || query.indexOf(city) > query.indexOf(dst)) {
                        dst = city;
                    }
                }
            }
        }

        String date = null;
        Matcher absolute = Pattern.compile("绝对日期：\\s*((?:19|20)\\d{2}-\\d{2}-\\d{2})").matcher(query);
        if (absolute.find()) {
            date = absolute.group(1);
        } else if (query.contains("大后天")) {
            date = today.plusDays(3).format(DATE_FMT);
        } else if (query.contains("后天")) {
            date = today.plusDays(2).format(DATE_FMT);
        } else if (query.contains("明天")) {
            date = today.plusDays(1).format(DATE_FMT);
        } else if (query.contains("今天")) {
            date = today.format(DATE_FMT);
        } else {
            Matcher em = DATE_EXPLICIT.matcher(query);
            if (em.find()) {
                date = formatDate(Integer.parseInt(em.group(1)), em.group(2), em.group(3));
            } else {
                Matcher mm = DATE_MD.matcher(query);
                if (mm.find()) {
                    date = formatDate(today.getYear(), mm.group(1), mm.group(2));
                }
            }
        }

        slots.put("departure", dep);
        slots.put("destination", dst);
        slots.put("date", date);
        slots.put("budget", extractBudget(query));
        return slots;
    }

    private static String formatDate(int year, String month, String day) {
        return String.format(Locale.ROOT, "%04d-%02d-%02d", year, Integer.parseInt(month), Integer.parseInt(day));
    }

    private static String extractBudget(String query) {
        Matcher bm = Pattern.compile("(?<![\\d.])(\\d+(?:\\.\\d+)?)\\s*(?:元|块)?\\s*预算").matcher(query);
        if (bm.find()) {
            return bm.group(1);
        }
        Matcher bp = Pattern.compile("预算\\s*(?:改为|调整为|改成|为|[:：])?\\s*(\\d+(?:\\.\\d+)?)").matcher(query);
        return bp.find() ? bp.group(1) : null;
    }

    /** 补全缺失的必要槽位后的展示文本（演示消歧补全的可见性）。 */
    public static String shortSlots(Map<String, String> slots) {
        return String.format("出发=%s 到达=%s 日期=%s 预算=%s",
                slots.get("departure"), slots.get("destination"), slots.get("date"),
                slots.get("budget") == null ? "未给定" : slots.get("budget"));
    }
}
