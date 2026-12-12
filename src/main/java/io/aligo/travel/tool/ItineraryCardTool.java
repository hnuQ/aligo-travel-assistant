package io.aligo.travel.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 行程卡片工具：校验本轮查询所得候选，保留可核实结果和待补项。
 *
 * <p>对应文章"出差事项收集 → 行程规划 → 一键下单"业务闭环中的卡片生成步骤。
 * 输出层会把它作为 card 事件推给前端（映射关系见 TaskCollector 的注释）。
 */
@Component
public class ItineraryCardTool {

    private static final ObjectMapper OM = new ObjectMapper();

    public String build_itinerary_card(String departure, String destination, String date,
                                       String flightNo, String hotelName) {
        return build_itinerary_card(departure, destination, date, flightNo, hotelName, null);
    }

    @Tool(description = "按本轮查询结果校验机票、酒店、天气和预算，保留可用结果并给出未验证项。")
    public String build_itinerary_card(
            @ToolParam(name = "departure", description = "出发城市") String departure,
            @ToolParam(name = "destination", description = "到达城市") String destination,
            @ToolParam(name = "date", description = "日期 yyyy-MM-dd") String date,
            @ToolParam(name = "flightNo", description = "选定航班候选编号，空则选第一班") String flightNo,
            @ToolParam(name = "hotelName", description = "酒店候选编号或名称，空则选第一家") String hotelName,
            ItineraryQuotes quotes) {
        List<String> issues = new ArrayList<>();
        boolean hasRoute = hasText(departure) && hasText(destination) && !departure.equals(destination);
        if (!hasRoute || (quotes != null && !quotes.routeProvided)) {
            issues.add("待补有效的出发城市和目的地");
        }
        boolean hasDate = validDate(date);
        if (!hasDate || (quotes != null && !quotes.dateProvided)) {
            issues.add("待补有效出发日期（yyyy-MM-dd）");
        }
        JsonNode flight = null;
        JsonNode hotel = null;
        if (quotes != null && hasRoute && hasDate) {
            if (matches(quotes.flight, "route", departure + "→" + destination)
                    && matches(quotes.flight, "date", date)) {
                flight = select(quotes.flight.path("flights"), flightNo, "flightNo", "flightNo");
            }
            if (matches(quotes.hotel, "city", destination) && matches(quotes.hotel, "checkInDate", date)) {
                hotel = select(quotes.hotel.path("hotels"), hotelName, "candidateId", "name");
            }
        }
        if (flight == null) {
            issues.add("机票未验证：缺少匹配路线、日期及候选编号的报价");
        } else if (!LocalTime.parse(flight.path("arr").asText()).isAfter(LocalTime.parse(flight.path("dep").asText()))) {
            issues.add("航班时段冲突：本次行程的到达时间必须晚于起飞时间");
        }
        if (hotel == null) {
            issues.add("酒店未验证：缺少匹配目的地、入住日期及候选编号的报价");
        } else if (flight != null && LocalTime.parse(flight.path("arr").asText())
                .isAfter(LocalTime.parse(hotel.path("checkInUntil").asText()))) {
            issues.add("入住时段冲突：航班到达晚于酒店最晚入住时间");
        }
        if (quotes == null || !hasText(destination) || !matches(quotes.weather, "city", destination)) {
            issues.add("目的地天气未验证");
        }
        Integer total = null;
        if (flight != null && hotel != null) {
            total = flight.path("price").asInt() + hotel.path("price").asInt() * quotes.hotel.path("nights").asInt();
        }
        BigDecimal budget = quotes != null && hasText(quotes.budget) ? new BigDecimal(quotes.budget) : null;
        if (total != null && budget != null && BigDecimal.valueOf(total).compareTo(budget) > 0) {
            issues.add("机票与住宿合计 ¥" + total + "，超出预算 ¥" + BigDecimal.valueOf(total).subtract(budget));
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "itinerary");
        card.put("departure", departure);
        card.put("destination", destination);
        card.put("date", date);
        if (flight != null) {
            card.put("flightNo", flight.path("flightNo").asText());
            card.put("flightPrice", flight.path("price").asInt());
            card.put("flightQuote", evidence(quotes.flight, flight));
        }
        if (hotel != null) {
            card.put("hotelName", hotel.path("name").asText());
            card.put("hotelPrice", hotel.path("price").asInt());
            card.put("nights", quotes.hotel.path("nights").asInt());
            card.put("hotelQuote", evidence(quotes.hotel, hotel));
        }
        card.put("totalEstimate", total);
        card.put("budget", budget);
        card.put("issues", issues);
        card.put("ready", issues.isEmpty());
        try {
            return OM.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化行程卡片失败", e);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean validDate(String value) {
        if (!hasText(value)) {
            return false;
        }
        try {
            LocalDate.parse(value);
            return true;
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    private static boolean matches(JsonNode quoted, String field, String expected) {
        return quoted != null && expected.equals(quoted.path(field).asText());
    }

    private static JsonNode select(JsonNode candidates, String key, String idField, String nameField) {
        for (JsonNode candidate : candidates) {
            if (!hasText(key) || matches(candidate, idField, key) || matches(candidate, nameField, key)) {
                return candidate;
            }
        }
        return null;
    }

    private static Map<String, JsonNode> evidence(JsonNode quote, JsonNode candidate) {
        return Map.of("source", quote.path("source"), "quotedAt", quote.path("quotedAt"),
                "status", quote.path("quoteStatus"), "candidate", candidate);
    }
}
