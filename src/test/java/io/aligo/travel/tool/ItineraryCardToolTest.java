package io.aligo.travel.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.agent.PromptStore;
import io.aligo.travel.agent.SubAgentFactory;
import io.aligo.travel.config.TravelProperties;
import io.aligo.travel.context.DynamicPromptStateMachine;
import io.aligo.travel.context.MemorySharingPolicy;
import io.aligo.travel.context.SessionMemoryManager;
import io.aligo.travel.intent.IntentClassifier;
import io.aligo.travel.model.ModelFactory;
import io.aligo.travel.observe.FlowTracer;
import io.aligo.travel.rag.KnowledgeBaseService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ItineraryCardToolTest {
    private static final String DATE = "2027-01-03";
    private final TravelTools travel = new TravelTools();
    private final ItineraryCardTool itinerary = new ItineraryCardTool();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void chatUsesRunScopedQuotesAndTheUserBudget(@TempDir Path workspace) {
        ModelFactory models = new ModelFactory(new TravelProperties());
        SessionMemoryManager memory = new SessionMemoryManager();
        SubAgentFactory agents = new SubAgentFactory(models, travel, itinerary,
                new KnowledgeBaseService.KnowledgeTool(new KnowledgeBaseService()),
                new ApprovalTool(workspace.resolve("approvals.json")));
        OrchestratorService chat = new OrchestratorService(new IntentClassifier(), new DynamicPromptStateMachine(),
                new MemorySharingPolicy(memory), memory, agents, models, new FlowTracer.Store(), new PromptStore());
        List<JsonNode> cards = new ArrayList<>();
        List<String> events = new ArrayList<>();
        chat.handle(new OrchestratorService.ChatRequest("p1-test", "demo-user", "tenant-demo",
                "为我规划行程：2027/1/3杭州到上海出差，预算：80.50元", "p1"), (type, payload) -> {
                    events.add(type);
                    if ("card".equals(type)) {
                        cards.add(mapper.valueToTree(payload).path("data"));
                    }
                });

        assertTrue(events.contains("done"));
        assertFalse(events.contains("error") || events.contains("warn"));
        JsonNode flight = card(cards, "flight");
        JsonNode itineraryCard = card(cards, "itinerary");
        assertEquals(flight.path("flights").get(0), itineraryCard.path("flightQuote").path("candidate"));
        assertEquals(80.50, itineraryCard.path("budget").asDouble());
        assertFalse(itineraryCard.path("ready").asBoolean());
        assertTrue(itineraryCard.path("issues").toString().contains("超出预算"));
    }

    @Test
    void usesSelectedQuotesAndNightCount() throws Exception {
        ItineraryQuotes quotes = fullQuotes("5000");
        JsonNode flight = quotes.flight.path("flights").get(1);
        JsonNode hotel = quotes.hotel.path("hotels").get(2);
        JsonNode card = mapper.readTree(itinerary.build_itinerary_card("杭州", "上海", DATE,
                flight.path("flightNo").asText(), hotel.path("candidateId").asText(), quotes));
        assertTrue(card.path("ready").asBoolean());
        assertEquals(flight, card.path("flightQuote").path("candidate"));
        assertEquals(hotel, card.path("hotelQuote").path("candidate"));
        assertEquals(flight.path("price").asInt() + hotel.path("price").asInt() * 2,
                card.path("totalEstimate").asInt());
        assertEquals("simulated", card.path("hotelQuote").path("status").asText());
        assertEquals(quotes.hotel.path("quotedAt"), card.path("hotelQuote").path("quotedAt"));
    }

    @Test
    void rejectsBudgetAndTimeConflicts() throws Exception {
        ItineraryQuotes quotes = fullQuotes("100");
        ObjectNode flight = (ObjectNode) quotes.flight.path("flights").get(0);
        flight.set("arr", flight.path("dep"));
        JsonNode card = build(quotes);
        assertFalse(card.path("ready").asBoolean());
        assertTrue(card.path("issues").toString().contains("超出预算"));
        assertTrue(card.path("issues").toString().contains("航班时段冲突"));
    }

    @Test
    void rejectsArrivalAfterTheHotelCheckInWindow() throws Exception {
        ItineraryQuotes quotes = fullQuotes(null);
        ObjectNode flight = (ObjectNode) quotes.flight.path("flights").get(0);
        flight.put("dep", "19:00");
        flight.put("arr", "21:30");
        JsonNode card = build(quotes);
        assertFalse(card.path("ready").asBoolean());
        assertTrue(card.path("issues").toString().contains("入住时段冲突"));
    }

    @Test
    void preservesAvailableQuoteWhenHotelLookupFails() throws Exception {
        ItineraryQuotes quotes = new ItineraryQuotes(null, true, true);
        travel.flight_search("杭州", "上海", DATE, quotes);
        JsonNode card = build(quotes);
        assertFalse(card.path("ready").asBoolean());
        assertTrue(card.has("flightQuote"));
        assertFalse(card.has("hotelQuote"));
        assertTrue(card.path("totalEstimate").isNull());
        assertTrue(card.path("issues").toString().contains("酒店未验证"));
    }

    @Test
    void doesNotUseUnknownCandidatesOrQuotesFromAnotherDate() throws Exception {
        ItineraryQuotes quotes = fullQuotes(null);
        travel.hotel_search("上海", "2027-01-04", 1, quotes);
        JsonNode card = mapper.readTree(itinerary.build_itinerary_card("杭州", "上海", DATE,
                "UNKNOWN", "", quotes));
        assertFalse(card.path("ready").asBoolean());
        assertFalse(card.has("flightQuote"));
        assertFalse(card.has("hotelQuote"));
    }

    private JsonNode build(ItineraryQuotes quotes) throws Exception {
        return mapper.readTree(itinerary.build_itinerary_card("杭州", "上海", DATE, "", "", quotes));
    }

    private ItineraryQuotes fullQuotes(String budget) {
        ItineraryQuotes quotes = new ItineraryQuotes(budget, true, true);
        travel.flight_search("杭州", "上海", DATE, quotes);
        travel.hotel_search("上海", DATE, 2, quotes);
        travel.weather_query("上海", quotes);
        return quotes;
    }

    private static JsonNode card(List<JsonNode> cards, String type) {
        return cards.stream().filter(card -> type.equals(card.path("_card").asText())).findFirst().orElseThrow();
    }
}
