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
}
