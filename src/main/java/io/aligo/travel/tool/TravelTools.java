package io.aligo.travel.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 商旅信息查询工具：机票 / 酒店 / 天气 / 时间转化。
 *
 * <p>结果 JSON 内置 {@code _card} 标记，流式输出层在 tool_result 事件中直接
 * 抽成前端卡片渲染（对应文章"维护卡片数据与任务的映射关系"的输出层职责）。
 * 数据为基于城市哈希的确定性伪数据，保证演示可复现。
 */
@Component
public class TravelTools {

    private static final ObjectMapper OM = new ObjectMapper();

    public String flight_search(String departure, String destination, String date) {
        return flight_search(departure, destination, date, null);
    }

    @Tool(description = "查询机票。返回候选航班列表（航班号/时刻/价格），供用户点选。")
    public String flight_search(
            @ToolParam(name = "departure", description = "出发城市，如杭州") String departure,
            @ToolParam(name = "destination", description = "到达城市，如上海") String destination,
            @ToolParam(name = "date", description = "出发日期，yyyy-MM-dd") String date,
            ItineraryQuotes quotes) {
        requireText(departure, "出发城市");
        requireText(destination, "到达城市");
        requireDate(date, "出发日期");
        int seed = (departure + destination).hashCode();
        List<Map<String, Object>> flights = new java.util.ArrayList<>();
        String[] carriers = {"MU", "CA", "CZ", "HO", "GJ"};
        for (int i = 0; i < 3; i++) {
            int price = 380 + Math.abs(seed + i * 37) % 420;
            int hour = 7 + Math.abs(seed + i * 11) % 13;
            String no = carriers[Math.abs(seed + i) % carriers.length] + (1000 + Math.abs(seed + i * 53) % 9000);
            Map<String, Object> flight = new LinkedHashMap<>();
            flight.put("flightNo", no);
            flight.put("dep", String.format("%02d:%02d", hour, (i * 25) % 60));
            flight.put("arr", String.format("%02d:%02d", hour + 2, (i * 25) % 60));
            flight.put("price", price);
            flight.put("cabin", "经济舱");
            flights.add(flight);
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "flight");
        card.put("route", departure + "→" + destination);
        card.put("date", date);
        card.put("flights", flights);
        stampQuote(card);
        if (quotes != null) {
            quotes.flight = OM.valueToTree(card);
        }
        return toJson(card);
    }

    public String hotel_search(String city, String checkInDate, int nights) {
        return hotel_search(city, checkInDate, nights, null);
    }

    @Tool(description = "查询酒店。返回候选编号、名称、每晚报价与最晚入住时间。")
    public String hotel_search(
            @ToolParam(name = "city", description = "城市，如上海") String city,
            @ToolParam(name = "checkInDate", description = "入住日期，yyyy-MM-dd") String checkInDate,
            @ToolParam(name = "nights", description = "间夜数") int nights,
            ItineraryQuotes quotes) {
        requireText(city, "城市");
        requireDate(checkInDate, "入住日期");
        if (nights < 1 || nights > 365) {
            throw new IllegalArgumentException("间夜数必须在1到365之间");
        }
        int seed = city.hashCode();
        String[] names = {"全季酒店", "如家商旅", "亚朵酒店", "汉庭优佳", "桔子水晶"};
        String[] checkInUntil = {"21:00", "22:00", "23:59"};
        List<Map<String, Object>> hotels = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int price = 260 + Math.abs(seed + i * 41) % 380;
            Map<String, Object> hotel = new LinkedHashMap<>();
            hotel.put("name", city + names[Math.abs(seed + i) % names.length]);
            hotel.put("candidateId", city + "-" + (i + 1));
            hotel.put("checkInUntil", checkInUntil[i]);
            hotel.put("stars", 3 + Math.abs(seed + i) % 3);
            hotel.put("price", price);
            hotel.put("withinPolicy", price <= 500);
            hotels.add(hotel);
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "hotel");
        card.put("city", city);
        card.put("checkInDate", checkInDate);
        card.put("nights", nights);
        card.put("hotels", hotels);
        stampQuote(card);
        if (quotes != null) {
            quotes.hotel = OM.valueToTree(card);
        }
        return toJson(card);
    }

    public String weather_query(String city) {
        return weather_query(city, null);
    }

    @Tool(description = "查询天气。返回目的地天气概况，供行程体验评估。")
    public String weather_query(
            @ToolParam(name = "city", description = "城市，如上海") String city,
            ItineraryQuotes quotes) {
        requireText(city, "城市");
        int seed = city.hashCode();
        String[] w = {"晴", "多云", "小雨", "阴", "雷阵雨"};
        String cond = w[Math.abs(seed) % w.length];
        int high = 18 + Math.abs(seed) % 15;
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "weather");
        card.put("city", city);
        card.put("condition", cond);
        card.put("high", high);
        card.put("low", high - 7);
        card.put("tip", "出行注意温差");
        if (quotes != null) {
            quotes.weather = OM.valueToTree(card);
        }
        return toJson(card);
    }

    private static void stampQuote(Map<String, Object> card) {
        card.put("source", "内置模拟查询");
        card.put("quotedAt", Instant.now().toString());
        card.put("quoteStatus", "simulated");
    }

    @Tool(description = "日期时间转化：把口语化时间表达转成具体日期。")
    public String parse_time(
            @ToolParam(name = "expression", description = "口语时间表达，如'后天上午'") String expression) {
        requireText(expression, "时间表达");
        java.time.LocalDate d = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        int offset = expression.contains("大后天") ? 3 : expression.contains("后天") ? 2
                : expression.contains("明天") ? 1 : 0;
        java.time.LocalDate t = d.plusDays(offset);
        String slot = expression.contains("上午") ? "上午" : expression.contains("下午") ? "下午" : "全天";
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "time");
        card.put("expression", expression);
        card.put("parsedDate", t.toString());
        card.put("slot", slot);
        card.put("weekday", weekday(t));
        return toJson(card);
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + "不能为空");
        }
    }

    private static void requireDate(String value, String field) {
        requireText(value, field);
        try {
            java.time.LocalDate.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException(field + "必须为yyyy-MM-dd格式", e);
        }
    }

    private static String toJson(Map<String, Object> card) {
        try {
            return OM.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化商旅查询卡片失败", e);
        }
    }

    private String weekday(java.time.LocalDate d) {
        return "周" + "一二三四五六日".charAt(d.getDayOfWeek().getValue() - 1);
    }
}
