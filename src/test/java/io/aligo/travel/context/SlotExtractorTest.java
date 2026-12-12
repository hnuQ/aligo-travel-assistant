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
    void extractsKnownCitiesWithoutConsumingAdjacentWords() {
        var slots = SlotExtractor.extract("为我规划行程：2027年1月3日杭州到上海出差，预算5000元",
                LocalDate.of(2027, 1, 1));
        assertEquals("杭州", slots.get("departure"));
        assertEquals("上海", slots.get("destination"));
    }
}
