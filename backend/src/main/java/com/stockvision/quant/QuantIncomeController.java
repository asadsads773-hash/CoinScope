package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantIncomeController {
    private final QuantIncomeService service;
    private final QuantIncomeService realService;
    private final QuantIncomeAttributionService attribution;
    private final QuantIncomeAttributionService realAttribution;
    public QuantIncomeController(@Qualifier("quantIncomeService") QuantIncomeService service,
                                @Qualifier("quantRealIncomeService") QuantIncomeService realService,
                                @Qualifier("quantIncomeAttributionService") QuantIncomeAttributionService attribution,
                                @Qualifier("quantRealIncomeAttributionService") QuantIncomeAttributionService realAttribution) {
        this.service=service;this.realService=realService;this.attribution=attribution;this.realAttribution=realAttribution;
    }
    @GetMapping("/api/quant/live/overview") public JsonNode overview(){return service.overview();}
    @GetMapping("/api/quant/real/overview") public JsonNode realOverview(){return realService.overview();}
    @GetMapping("/api/quant/live/income") public JsonNode income(){return service.income();}
    @GetMapping("/api/quant/live/strategy-income") public JsonNode strategyIncome(){return service.strategyIncome();}
    @GetMapping("/api/quant/live/trade-costs") public JsonNode tradeCosts(){return service.costAnalysis();}
    @GetMapping("/api/quant/live/income-attribution")
    public JsonNode incomeAttribution(@RequestHeader("X-Paper-Account") String accountId){
        return attribution.attribution(accountId);
    }
    @GetMapping("/api/quant/real/income") public JsonNode realIncome(){return realService.income();}
    @GetMapping("/api/quant/real/strategy-income") public JsonNode realStrategyIncome(){return realService.strategyIncome();}
    @GetMapping("/api/quant/real/trade-costs") public JsonNode realTradeCosts(){return realService.costAnalysis();}
    @GetMapping("/api/quant/real/income-attribution")
    public JsonNode realIncomeAttribution(@RequestHeader("X-Paper-Account") String accountId){
        return realAttribution.attribution(accountId);
    }
}
