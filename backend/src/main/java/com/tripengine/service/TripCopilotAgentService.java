package com.tripengine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tripengine.config.TripEngineProperties;
import com.tripengine.domain.enums.TripPace;
import com.tripengine.dto.request.AgentChatRequest;
import com.tripengine.dto.request.ReoptimizeDayRequest;
import com.tripengine.dto.request.UpdateStopRequest;
import com.tripengine.dto.response.AgentChatResponse;
import com.tripengine.dto.response.DayPlanResponse;
import com.tripengine.dto.response.StopResponse;
import com.tripengine.dto.response.TripResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * Conversational Itinerary Editor ("Trip Copilot") powered by native Gemini Function Calling.
 * The LLM interprets user intent and selects bounded tool calls, while TripGenerationOrchestrator
 * executes every edit deterministically against PostGIS-cached POIs and OSRM routing.
 */
@Service
public class TripCopilotAgentService {

    private static final Logger log = LoggerFactory.getLogger(TripCopilotAgentService.class);
    private static final int MAX_AGENT_TURNS = 4;
    private static final int MAX_HISTORY_TURNS = 8;

    private final RestClient externalRestClient;
    private final TripEngineProperties properties;
    private final ObjectMapper objectMapper;
    private final TripGenerationOrchestrator orchestrator;

    public TripCopilotAgentService(
            @Qualifier("externalRestClient") RestClient externalRestClient,
            TripEngineProperties properties,
            ObjectMapper objectMapper,
            TripGenerationOrchestrator orchestrator) {
        this.externalRestClient = externalRestClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.orchestrator = orchestrator;
    }

    public AgentChatResponse chat(UUID tripId, AgentChatRequest request) {
        TripResponse currentTrip = orchestrator.getTrip(tripId);

        String apiKey = properties.external().geminiApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return new AgentChatResponse(
                    "Trip Copilot is unavailable right now because the Gemini API key is not configured.",
                    List.of(),
                    currentTrip,
                    false
            );
        }

        int activeDay = (request.activeDay() != null && request.activeDay() >= 1 && request.activeDay() <= currentTrip.days())
                ? request.activeDay()
                : 1;

        List<String> actionsTaken = new ArrayList<>();
        boolean modified = false;

        ArrayNode contents = buildInitialContents(request);
        ObjectNode toolsSpec = buildToolsSpec();
        String systemPrompt = buildSystemPrompt(currentTrip, activeDay);

        String finalReply = null;

        try {
            for (int turn = 0; turn < MAX_AGENT_TURNS; turn++) {
                JsonNode modelContent = callGemini(systemPrompt, contents, toolsSpec, apiKey);
                if (modelContent == null || !modelContent.has("parts")) {
                    break;
                }

                // Preserve exact model turn (including thought signatures / multiple calls)
                contents.add(modelContent);

                List<JsonNode> functionCalls = new ArrayList<>();
                StringBuilder textParts = new StringBuilder();
                for (JsonNode part : modelContent.path("parts")) {
                    if (part.has("functionCall")) {
                        functionCalls.add(part.get("functionCall"));
                    } else if (part.has("text")) {
                        if (!textParts.isEmpty()) textParts.append("\n");
                        textParts.append(part.get("text").asText());
                    }
                }

                if (functionCalls.isEmpty()) {
                    finalReply = textParts.toString().trim();
                    break;
                }

                // Execute all tool calls requested in this turn deterministically
                ObjectNode toolResponseTurn = objectMapper.createObjectNode();
                toolResponseTurn.put("role", "user");
                ArrayNode responseParts = toolResponseTurn.putArray("parts");

                for (JsonNode fc : functionCalls) {
                    String toolName = fc.path("name").asText("");
                    JsonNode args = fc.path("args");
                    ToolExecutionResult exec = executeTool(tripId, toolName, args, currentTrip);
                    if (exec.modified()) {
                        modified = true;
                        currentTrip = orchestrator.getTrip(tripId);
                    }
                    if (exec.actionSummary() != null && !exec.actionSummary().isBlank()) {
                        actionsTaken.add(exec.actionSummary());
                    }

                    ObjectNode fnRespWrapper = objectMapper.createObjectNode();
                    ObjectNode fnResp = fnRespWrapper.putObject("functionResponse");
                    fnResp.put("name", toolName);
                    fnResp.set("response", objectMapper.valueToTree(exec.payload()));
                    responseParts.add(fnRespWrapper);
                }

                contents.add(toolResponseTurn);
            }
        } catch (Exception ex) {
            log.warn("Trip Copilot agent failed for trip {}: {}", tripId, ex.getMessage());
            TripResponse latest = modified ? orchestrator.getTrip(tripId) : currentTrip;
            return new AgentChatResponse(
                    modified
                            ? "I updated your itinerary, though I hit a snag summarizing the final result. Please review the updated schedule!"
                            : "Sorry, I couldn't process that request right now. Please try again in a moment.",
                    actionsTaken,
                    latest,
                    modified
            );
        }

        TripResponse updatedTrip = modified ? orchestrator.getTrip(tripId) : currentTrip;
        if (finalReply == null || finalReply.isBlank()) {
            finalReply = modified
                    ? "Done! I've updated your itinerary based on your request."
                    : "I checked your itinerary — let me know what you'd like to adjust!";
        }

        return new AgentChatResponse(finalReply, actionsTaken, updatedTrip, modified);
    }

    private JsonNode callGemini(String systemPrompt, ArrayNode contents, ObjectNode toolsSpec, String apiKey) throws Exception {
        String model = properties.external().geminiModel();
        String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                + model + ":generateContent?key=" + apiKey;

        ObjectNode body = objectMapper.createObjectNode();

        ObjectNode sysInstr = body.putObject("systemInstruction");
        sysInstr.putArray("parts").addObject().put("text", systemPrompt);

        body.set("contents", contents);

        ArrayNode toolsArr = body.putArray("tools");
        toolsArr.add(toolsSpec);

        ObjectNode genConfig = body.putObject("generationConfig");
        genConfig.put("temperature", 0.25);

        byte[] raw = externalRestClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(byte[].class);

        if (raw == null || raw.length == 0) {
            return null;
        }
        JsonNode envelope = objectMapper.readTree(raw);
        return envelope.path("candidates").path(0).path("content");
    }

    private ArrayNode buildInitialContents(AgentChatRequest request) {
        ArrayNode contents = objectMapper.createArrayNode();
        if (request.history() != null && !request.history().isEmpty()) {
            int start = Math.max(0, request.history().size() - MAX_HISTORY_TURNS);
            for (int i = start; i < request.history().size(); i++) {
                AgentChatRequest.ChatTurn turn = request.history().get(i);
                if (turn == null || turn.text() == null || turn.text().isBlank()) continue;
                String role = "model".equalsIgnoreCase(turn.role()) || "assistant".equalsIgnoreCase(turn.role())
                        ? "model"
                        : "user";
                ObjectNode node = contents.addObject();
                node.put("role", role);
                node.putArray("parts").addObject().put("text", turn.text().trim());
            }
        }
        ObjectNode userTurn = contents.addObject();
        userTurn.put("role", "user");
        userTurn.putArray("parts").addObject().put("text", request.message().trim());
        return contents;
    }

    private String buildSystemPrompt(TripResponse trip, int activeDay) {
        String symbol = "INR".equals(trip.currency()) ? "₹" : "EUR".equals(trip.currency()) ? "€" : "$";
        StringBuilder sb = new StringBuilder();
        sb.append("""
                You are RouteCraft Trip Copilot, a friendly, concise AI travel assistant embedded inside a trip planner.
                Help the user refine their real itinerary by calling the provided tools when edits are requested.

                Rules:
                - NEVER invent place names, stop IDs, or POI IDs. Only use stopIds from the itinerary below or poiIds returned by search_nearby_places.
                - When the user says "this day" or doesn't specify a day number, assume Day %d (their currently viewed day).
                - If the user asks to swap a stop (e.g., "swap dinner for cheaper street food"), first call search_nearby_places to find real cached alternatives, then call swap_stop with the best matching poiId.
                - If the user asks to make a day cheaper, lighter/relaxed, or refreshed while keeping favorites, call lock_stop on favorites if needed, remove_stop on unwanted stops, and/or reoptimize_day with dayBudgetOverride or paceOverride.
                - If the user only asks a question (tips, packing advice, budget summary, what's on Day 2), answer directly without modifying the trip.
                - Keep replies concise (2-4 sentences), warm, and specific about what changed and the updated cost.

                Current Trip Snapshot:
                - Destination: %s (%d days, %d travelers, %s pace)
                - Total Budget: %s%d | Estimated Cost: %s%d (Food: %s%d, Activities: %s%d)
                - Currently viewing: Day %d
                """.formatted(
                activeDay,
                trip.destination(), trip.days(), trip.peopleCount(), trip.pace().name(),
                symbol, trip.totalBudget(), symbol, trip.estimatedTotalCost(),
                symbol, trip.foodCost(), symbol, trip.activityCost(),
                activeDay
        ));

        for (DayPlanResponse day : trip.dayPlans()) {
            sb.append("\nDay ").append(day.dayNumber())
                    .append(" (").append(day.date())
                    .append(", Est. ").append(symbol).append(day.totalEstimatedCost())
                    .append(", ").append(day.totalTravelMinutes()).append(" min transit):\n");
            for (StopResponse s : day.stops()) {
                sb.append("  - ")
                        .append(s.name())
                        .append(" [stopId=").append(s.stopId())
                        .append(", poiId=").append(s.poiId())
                        .append(", slot=").append(s.slotType())
                        .append(", cat=").append(s.category())
                        .append(", time=").append(s.startTime()).append("-").append(s.endTime())
                        .append(", cost=").append(symbol).append(s.estimatedCost())
                        .append(", tier=").append(s.priceTier())
                        .append(", rating=").append(String.format(Locale.US, "%.1f", s.rating()))
                        .append(s.locked() ? ", LOCKED" : "")
                        .append("]\n");
            }
        }
        return sb.toString();
    }

    private ObjectNode buildToolsSpec() {
        ObjectNode wrapper = objectMapper.createObjectNode();
        ArrayNode decls = wrapper.putArray("functionDeclarations");

        // 1. lock_stop
        ObjectNode lockFn = decls.addObject();
        lockFn.put("name", "lock_stop");
        lockFn.put("description", "Lock or unlock a stop in the itinerary so re-optimization keeps it fixed.");
        ObjectNode lockParams = lockFn.putObject("parameters");
        lockParams.put("type", "OBJECT");
        ObjectNode lockProps = lockParams.putObject("properties");
        lockProps.putObject("stopId").put("type", "STRING").put("description", "UUID of the stop from the trip snapshot");
        lockProps.putObject("locked").put("type", "BOOLEAN").put("description", "true to lock, false to unlock");
        lockParams.putArray("required").add("stopId").add("locked");

        // 2. remove_stop
        ObjectNode rmFn = decls.addObject();
        rmFn.put("name", "remove_stop");
        rmFn.put("description", "Remove a stop from the itinerary and recalculate the trip budget.");
        ObjectNode rmParams = rmFn.putObject("parameters");
        rmParams.put("type", "OBJECT");
        ObjectNode rmProps = rmParams.putObject("properties");
        rmProps.putObject("stopId").put("type", "STRING").put("description", "UUID of the stop to remove");
        rmParams.putArray("required").add("stopId");

        // 3. search_nearby_places
        ObjectNode searchFn = decls.addObject();
        searchFn.put("name", "search_nearby_places");
        searchFn.put("description", "Search real, unscheduled alternative places near the destination from the PostGIS cache.");
        ObjectNode searchParams = searchFn.putObject("parameters");
        searchParams.put("type", "OBJECT");
        ObjectNode searchProps = searchParams.putObject("properties");
        searchProps.putObject("category").put("type", "STRING")
                .put("description", "Optional filter: FOOD, RESTAURANT, CAFE, ATTRACTION, CULTURE, NATURE, ADVENTURE, SHOPPING, NIGHTLIFE, or ANY");
        searchProps.putObject("maxPriceTier").put("type", "INTEGER")
                .put("description", "Optional maximum price tier (1=budget/street food, 2=moderate, 3=upscale, 4=luxury)");
        searchProps.putObject("keyword").put("type", "STRING")
                .put("description", "Optional keyword to match place name or local tip (e.g. 'street', 'rooftop', 'museum')");

        // 4. swap_stop
        ObjectNode swapFn = decls.addObject();
        swapFn.put("name", "swap_stop");
        swapFn.put("description", "Replace an existing stop in the itinerary with a real place returned by search_nearby_places.");
        ObjectNode swapParams = swapFn.putObject("parameters");
        swapParams.put("type", "OBJECT");
        ObjectNode swapProps = swapParams.putObject("properties");
        swapProps.putObject("stopId").put("type", "STRING").put("description", "UUID of the existing stop to replace");
        swapProps.putObject("newPoiId").put("type", "STRING").put("description", "UUID of the replacement POI from search_nearby_places");
        swapParams.putArray("required").add("stopId").add("newPoiId");

        // 5. reoptimize_day
        ObjectNode reoptFn = decls.addObject();
        reoptFn.put("name", "reoptimize_day");
        reoptFn.put("description", "Re-optimize an entire day while preserving locked stops, optionally adjusting that day's budget or pace.");
        ObjectNode reoptParams = reoptFn.putObject("parameters");
        reoptParams.put("type", "OBJECT");
        ObjectNode reoptProps = reoptParams.putObject("properties");
        reoptProps.putObject("dayNumber").put("type", "INTEGER").put("description", "1-based day number to re-optimize");
        ObjectNode exArr = reoptProps.putObject("excludePoiIds");
        exArr.put("type", "ARRAY");
        exArr.putObject("items").put("type", "STRING");
        exArr.put("description", "Optional list of poiIds to exclude from the refreshed day");
        reoptProps.putObject("dayBudgetOverride").put("type", "INTEGER")
                .put("description", "Optional stricter or higher budget cap for this specific day in the trip currency");
        reoptProps.putObject("paceOverride").put("type", "STRING")
                .put("description", "Optional pace override for this day: RELAXED, MODERATE, or PACKED");
        reoptParams.putArray("required").add("dayNumber");

        return wrapper;
    }

    private ToolExecutionResult executeTool(UUID tripId, String toolName, JsonNode args, TripResponse tripSnapshot) {
        try {
            return switch (toolName) {
                case "lock_stop" -> {
                    UUID stopId = UUID.fromString(args.path("stopId").asText());
                    boolean locked = args.path("locked").asBoolean(true);
                    StopResponse updated = orchestrator.updateStop(tripId, stopId, new UpdateStopRequest(locked));
                    String action = (locked ? "Locked " : "Unlocked ") + updated.name();
                    yield new ToolExecutionResult(true, action, Map.of(
                            "status", "ok",
                            "stopName", updated.name(),
                            "locked", updated.locked()
                    ));
                }
                case "remove_stop" -> {
                    UUID stopId = UUID.fromString(args.path("stopId").asText());
                    String name = findStopName(tripSnapshot, stopId).orElse("stop");
                    orchestrator.deleteStop(tripId, stopId);
                    yield new ToolExecutionResult(true, "Removed " + name, Map.of(
                            "status", "ok",
                            "removedStop", name
                    ));
                }
                case "search_nearby_places" -> {
                    String category = args.has("category") && !args.get("category").isNull()
                            ? args.get("category").asText() : null;
                    Integer maxTier = args.has("maxPriceTier") && !args.get("maxPriceTier").isNull()
                            ? args.get("maxPriceTier").asInt() : null;
                    String keyword = args.has("keyword") && !args.get("keyword").isNull()
                            ? args.get("keyword").asText() : null;
                    List<Map<String, Object>> places = orchestrator.searchAlternativePois(tripId, category, maxTier, keyword);
                    yield new ToolExecutionResult(false, null, Map.of(
                            "status", "ok",
                            "count", places.size(),
                            "places", places
                    ));
                }
                case "swap_stop" -> {
                    UUID stopId = UUID.fromString(args.path("stopId").asText());
                    UUID newPoiId = UUID.fromString(args.path("newPoiId").asText());
                    String oldName = findStopName(tripSnapshot, stopId).orElse("stop");
                    StopResponse swapped = orchestrator.swapStop(tripId, stopId, newPoiId);
                    yield new ToolExecutionResult(true, "Swapped " + oldName + " → " + swapped.name(), Map.of(
                            "status", "ok",
                            "previousStop", oldName,
                            "newStop", swapped.name(),
                            "newEstimatedCost", swapped.estimatedCost(),
                            "priceTier", swapped.priceTier()
                    ));
                }
                case "reoptimize_day" -> {
                    int dayNumber = args.path("dayNumber").asInt(1);
                    List<UUID> excludePoiIds = new ArrayList<>();
                    if (args.has("excludePoiIds") && args.get("excludePoiIds").isArray()) {
                        for (JsonNode idNode : args.get("excludePoiIds")) {
                            try {
                                excludePoiIds.add(UUID.fromString(idNode.asText()));
                            } catch (IllegalArgumentException ignored) {
                            }
                        }
                    }
                    Integer budgetOverride = args.has("dayBudgetOverride") && !args.get("dayBudgetOverride").isNull()
                            ? args.get("dayBudgetOverride").asInt() : null;
                    TripPace paceOverride = null;
                    if (args.has("paceOverride") && !args.get("paceOverride").isNull()) {
                        try {
                            paceOverride = TripPace.valueOf(args.get("paceOverride").asText().trim().toUpperCase(Locale.ROOT));
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                    DayPlanResponse replanned = orchestrator.reoptimizeDay(
                            tripId,
                            dayNumber,
                            new ReoptimizeDayRequest(excludePoiIds, List.of(), budgetOverride, paceOverride)
                    );
                    List<String> stopNames = replanned.stops().stream().map(StopResponse::name).toList();
                    String action = "Re-optimized Day " + dayNumber
                            + (paceOverride != null ? " (" + paceOverride.name().toLowerCase(Locale.ROOT) + " pace)" : "");
                    yield new ToolExecutionResult(true, action, Map.of(
                            "status", "ok",
                            "dayNumber", dayNumber,
                            "stopCount", replanned.stops().size(),
                            "totalEstimatedCost", replanned.totalEstimatedCost(),
                            "totalTravelMinutes", replanned.totalTravelMinutes(),
                            "stops", stopNames
                    ));
                }
                default -> new ToolExecutionResult(false, null, Map.of(
                        "status", "error",
                        "message", "Unknown tool: " + toolName
                ));
            };
        } catch (Exception ex) {
            return new ToolExecutionResult(false, null, Map.of(
                    "status", "error",
                    "message", ex.getMessage() != null ? ex.getMessage() : "Tool execution failed"
            ));
        }
    }

    private Optional<String> findStopName(TripResponse trip, UUID stopId) {
        String target = stopId.toString();
        for (DayPlanResponse day : trip.dayPlans()) {
            for (StopResponse stop : day.stops()) {
                if (stop.stopId().toString().equals(target)) {
                    return Optional.of(stop.name());
                }
            }
        }
        return Optional.empty();
    }

    private record ToolExecutionResult(boolean modified, String actionSummary, Map<String, Object> payload) {}
}
