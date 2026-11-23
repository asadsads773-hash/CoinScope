package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Protected by the existing /api/quant/live/** operator permission rule. */
@RestController
public class QuantIncomeController {
    private final QuantIncomeService service;
    public QuantIncomeController(QuantIncomeService service){this.service=service;}
    @GetMapping("/api/quant/live/income") public JsonNode income(){return service.income();}
}
