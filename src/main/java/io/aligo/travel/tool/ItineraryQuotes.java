package io.aligo.travel.tool;

import com.fasterxml.jackson.databind.JsonNode;

/** 本轮子 Agent 的查询结果。每次运行创建独立实例。 */
public final class ItineraryQuotes {
    final String budget;
    final boolean routeProvided;
    final boolean dateProvided;
    volatile JsonNode flight;
    volatile JsonNode hotel;
    volatile JsonNode weather;

    public ItineraryQuotes(String budget, boolean routeProvided, boolean dateProvided) {
        this.budget = budget;
        this.routeProvided = routeProvided;
        this.dateProvided = dateProvided;
    }
}
