package com.stockvision.crypto;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/crypto")
public class WorkbenchOpportunityController {
    private final WorkbenchOpportunityService service;

    public WorkbenchOpportunityController(WorkbenchOpportunityService service) {
        this.service = service;
    }

    @GetMapping("/opportunities")
    public ResponseEntity<ObjectNode> latest(
            @RequestParam(required = false) String instIds,
            @RequestParam(defaultValue = "4H") String bar,
            @RequestParam(defaultValue = "8") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.latest(instIds, bar, limit));
    }
}
