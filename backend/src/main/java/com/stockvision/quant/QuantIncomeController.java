package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantIncomeController {
    private final QuantIncomeService service;
    private final QuantIncomeService realService;
    public QuantIncomeController(@Qualifier("quantIncomeService") QuantIncomeService service,
                                @Qualifier("quantRealIncomeService") QuantIncomeService realService) {
        this.service=service;this.realService=realService;
    }
    @GetMapping("/api/quant/live/income") public JsonNode income(){return service.income();}
    @GetMapping("/api/quant/live/strategy-income") public JsonNode strategyIncome(){return service.strategyIncome();}
    @GetMapping("/api/quant/real/income") public JsonNode realIncome(){return realService.income();}
    @GetMapping("/api/quant/real/strategy-income") public JsonNode realStrategyIncome(){return realService.strategyIncome();}
}
