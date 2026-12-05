package com.tripengine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripengine.config.TripEngineProperties;
import com.tripengine.domain.enums.PoiCategory;
import com.tripengine.domain.enums.SlotType;
import com.tripengine.domain.enums.TripPace;
import com.tripengine.dto.request.AgentChatRequest;
import com.tripengine.dto.request.UpdateStopRequest;
import com.tripengine.dto.response.AgentChatResponse;
import com.tripengine.dto.response.DayPlanResponse;
import com.tripengine.dto.response.StopResponse;
import com.tripengine.dto.response.TripResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TripCopilotAgentServiceTest {

    private static final String EXPECTED_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent?key=test-api-key";

    private TripEngineProperties testProperties() {
        return new TripEngineProperties(
                new TripEngineProperties.Tile(0.08, 7, 15000, 45000),
                new TripEngineProperties.External(
                        "https://nominatim.example", "https://overpass.example", "https://osrm.example",
                        "test-api-key", "gemini-3.1-flash-lite", "test-agent", 5000, 3000)
        );
    }

    @Test
    void executesLockStopToolAndReturnsUpdatedTrip() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build();

        UUID tripId = UUID.randomUUID();
        UUID stopId = UUID.randomUUID();
        UUID poiId = UUID.randomUUID();

        FakeOrchestrator orchestrator = new FakeOrchestrator(tripId, stopId, poiId);

        String turn1Body = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "functionCall": {
                          "name": "lock_stop",
                          "args": { "stopId": "%s", "locked": true }
                        }
                      }]
                    }
                  }]
                }
                """.formatted(stopId);

        String turn2Body = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{ "text": "Locked Hawa Mahal on Day 1 so it stays fixed!" }]
                    }
                  }]
                }
                """;

        mockServer.expect(requestTo(EXPECTED_URL))
                .andRespond(withSuccess(turn1Body, MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo(EXPECTED_URL))
                .andRespond(withSuccess(turn2Body, MediaType.APPLICATION_JSON));

        TripCopilotAgentService agent = new TripCopilotAgentService(
                builder.build(), testProperties(), new ObjectMapper(), orchestrator);

        AgentChatResponse response = agent.chat(
                tripId, new AgentChatRequest("Lock Hawa Mahal on Day 1", 1, List.of()));

        mockServer.verify();
        assertTrue(response.modified());
        assertEquals(List.of("Locked Hawa Mahal"), response.actionsTaken());
        assertTrue(response.reply().contains("Locked Hawa Mahal"));
        assertTrue(response.trip().dayPlans().get(0).stops().get(0).locked());
    }

    @Test
    void executesMultiStepSearchAndSwapFlow() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build();

        UUID tripId = UUID.randomUUID();
        UUID stopId = UUID.randomUUID();
        UUID poiId = UUID.randomUUID();
        UUID altPoiId = UUID.randomUUID();

        FakeOrchestrator orchestrator = new FakeOrchestrator(tripId, stopId, poiId);
        orchestrator.setAlternativePoi(altPoiId, "Laxmi Mishthan Bhandar", 600);

        String turn1Search = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "functionCall": {
                          "name": "search_nearby_places",
                          "args": { "category": "FOOD", "maxPriceTier": 1 }
                        }
                      }]
                    }
                  }]
                }
                """;

        String turn2Swap = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "functionCall": {
                          "name": "swap_stop",
                          "args": { "stopId": "%s", "newPoiId": "%s" }
                        }
                      }]
                    }
                  }]
                }
                """.formatted(stopId, altPoiId);

        String turn3Summary = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{ "text": "Swapped Hawa Mahal to Laxmi Mishthan Bhandar for ₹600." }]
                    }
                  }]
                }
                """;

        mockServer.expect(requestTo(EXPECTED_URL)).andRespond(withSuccess(turn1Search, MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo(EXPECTED_URL)).andRespond(withSuccess(turn2Swap, MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo(EXPECTED_URL)).andRespond(withSuccess(turn3Summary, MediaType.APPLICATION_JSON));

        TripCopilotAgentService agent = new TripCopilotAgentService(
                builder.build(), testProperties(), new ObjectMapper(), orchestrator);

        AgentChatResponse response = agent.chat(
                tripId, new AgentChatRequest("Swap stop for a cheap local spot", 1, List.of()));

        mockServer.verify();
        assertTrue(response.modified());
        assertEquals(List.of("Swapped Hawa Mahal → Laxmi Mishthan Bhandar"), response.actionsTaken());
        assertEquals("Laxmi Mishthan Bhandar", response.trip().dayPlans().get(0).stops().get(0).name());
    }

    private static class FakeOrchestrator extends TripGenerationOrchestrator {
        private final UUID tripId;
        private StopResponse currentStop;
        private UUID altPoiId;
        private String altPoiName;
        private int altPoiCost;

        FakeOrchestrator(UUID tripId, UUID stopId, UUID poiId) {
            super(null, null, null, null, null, null, null, null, null, null, null, null, null);
            this.tripId = tripId;
            this.currentStop = new StopResponse(
                    stopId, poiId, "Hawa Mahal", PoiCategory.CULTURE, SlotType.ACTIVITY,
                    0, LocalTime.of(9, 30), LocalTime.of(11, 0), 0, 1500, (short) 2, 4.7,
                    26.9239, 75.8267, false, false, Map.of()
            );
        }

        void setAlternativePoi(UUID id, String name, int cost) {
            this.altPoiId = id;
            this.altPoiName = name;
            this.altPoiCost = cost;
        }

        @Override
        public TripResponse getTrip(UUID id) {
            assertEquals(tripId, id);
            return new TripResponse(
                    tripId, "Jaipur, India", 26.9124, 75.7873, LocalDate.of(2026, 12, 10),
                    1, 2, 10000, "INR", TripPace.MODERATE, List.of("CULTURE"),
                    currentStop.estimatedCost(), 0, currentStop.estimatedCost(), "OSRM", true, 120L, Instant.now(),
                    List.of(new DayPlanResponse(1, LocalDate.of(2026, 12, 10),
                            currentStop.estimatedCost(), 0, "", List.of(currentStop)))
            );
        }

        @Override
        public StopResponse updateStop(UUID id, UUID stopId, UpdateStopRequest req) {
            currentStop = new StopResponse(
                    currentStop.stopId(), currentStop.poiId(), currentStop.name(), currentStop.category(),
                    currentStop.slotType(), currentStop.orderIndex(), currentStop.startTime(), currentStop.endTime(),
                    currentStop.travelMinsFromPrev(), currentStop.estimatedCost(), currentStop.priceTier(),
                    currentStop.rating(), currentStop.lat(), currentStop.lng(),
                    Boolean.TRUE.equals(req.isLocked()), currentStop.hoursEstimated(), currentStop.tags()
            );
            return currentStop;
        }

        @Override
        public List<Map<String, Object>> searchAlternativePois(
                UUID id, String categoryFilter, Integer maxPriceTier, String keyword) {
            return List.of(Map.of(
                    "poiId", altPoiId.toString(),
                    "name", altPoiName,
                    "category", "RESTAURANT",
                    "priceTier", 1,
                    "estimatedGroupCost", altPoiCost,
                    "rating", 4.6
            ));
        }

        @Override
        public StopResponse swapStop(UUID id, UUID stopId, UUID newPoiId) {
            assertEquals(altPoiId, newPoiId);
            currentStop = new StopResponse(
                    currentStop.stopId(), newPoiId, altPoiName, PoiCategory.RESTAURANT,
                    currentStop.slotType(), currentStop.orderIndex(), currentStop.startTime(), currentStop.endTime(),
                    currentStop.travelMinsFromPrev(), altPoiCost, (short) 1, 4.6,
                    26.9180, 75.8230, true, false, Map.of()
            );
            return currentStop;
        }
    }
}
