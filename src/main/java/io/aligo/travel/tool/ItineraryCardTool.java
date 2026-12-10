package io.aligo.travel.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 行程卡片工具：把机票 / 酒店 / 天气要素组装为一张结构化的"一键下单"卡片。
 *
 * <p>对应文章"出差事项收集 → 行程规划 → 一键下单"业务闭环中的卡片生成步骤。
 * 输出层会把它作为 card 事件推给前端（映射关系见 TaskCollector 的注释）。
 */
@Component
public class ItineraryCardTool {

    private static final ObjectMapper OM = new ObjectMapper();

    @Tool(description = "生成行程卡片：汇总去程机票、酒店、天气，提供一键下单入口。")
    public String build_itinerary_card(
            @ToolParam(name = "departure", description = "出发城市") String departure,
            @ToolParam(name = "destination", description = "到达城市") String destination,
            @ToolParam(name = "date", description = "日期 yyyy-MM-dd") String date,
            @ToolParam(name = "flightNo", description = "选定航班号，空则推荐第一班") String flightNo,
            @ToolParam(name = "hotelName", description = "选定酒店名，空则推荐第一家") String hotelName) {
        requireText(departure, "出发城市");
        requireText(destination, "到达城市");
        requireDate(date);
        flightNo = flightNo == null ? "" : flightNo;
        hotelName = hotelName == null ? "" : hotelName;
        int seed = (departure + destination).hashCode();
        String recFlight = "MU" + (1000 + Math.abs(seed) % 9000);
        String recHotel = destination + "全季酒店";
        int flightPrice = 380 + Math.abs(seed) % 420;
        int hotelPrice = 260 + Math.abs(seed + 41) % 380;
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "itinerary");
        card.put("departure", departure);
        card.put("destination", destination);
        card.put("date", date);
        card.put("flightNo", flightNo.isBlank() ? recFlight : flightNo);
        card.put("flightPrice", flightPrice);
        card.put("hotelName", hotelName.isBlank() ? recHotel : hotelName);
        card.put("hotelPrice", hotelPrice);
        card.put("totalEstimate", flightPrice + hotelPrice);
        card.put("orderUrl", "https://aligo.example.com/order/" + Math.abs(seed % 100000));
        try {
            return OM.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化行程卡片失败", e);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + "不能为空");
        }
    }

    private static void requireDate(String value) {
        requireText(value, "日期");
        try {
            java.time.LocalDate.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("日期必须为yyyy-MM-dd格式", e);
        }
    }
}
