package io.aligo.travel.context;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class SlotExtractorTest {
    @Test
    void normalizesDatesForTravelTools() {
        LocalDate today = LocalDate.of(2027, 1, 1);

        assertEquals("2027-01-03", SlotExtractor.extract("2027/1/3杭州到上海", today).get("date"));
        assertEquals("2027-01-03", SlotExtractor.extract("2027年1月3日杭州到上海", today).get("date"));
        assertEquals("2027-01-03", SlotExtractor.extract("1月3日杭州到上海", today).get("date"));
    }

    @Test
    void singleDestinationMeansArrivalAndRecoveredBudgetWins() {
        LocalDate today = LocalDate.of(2027, 1, 1);

        var approval = SlotExtractor.extract("为我提申请：2027/1/3去武汉出差，预算800", today);
        assertEquals(null, approval.get("departure"));
        assertEquals("武汉", approval.get("destination"));
        assertEquals("800", approval.get("budget"));

        var resumed = SlotExtractor.extract(
                "帮我规划，预算改为100元（沿用出发城市：杭州）（沿用目的地：上海）",
                today);
        assertEquals("杭州", resumed.get("departure"));
        assertEquals("上海", resumed.get("destination"));
        assertEquals("100", resumed.get("budget"));

        var recovered = SlotExtractor.extract(
                "帮我规划，预算改为100元（沿用目的地：上海）", today);
        assertEquals(null, recovered.get("departure"));
        assertEquals("上海", recovered.get("destination"));
    }

    @Test
    void extractsKnownCitiesWithoutConsumingAdjacentWords() {
        var slots = SlotExtractor.extract("为我规划行程：2027年1月3日杭州到上海出差，预算5000元",
                LocalDate.of(2027, 1, 1));
        assertEquals("杭州", slots.get("departure"));
        assertEquals("上海", slots.get("destination"));
    }
}
