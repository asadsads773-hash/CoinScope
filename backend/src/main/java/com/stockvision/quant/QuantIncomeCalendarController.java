package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.YearMonth;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class QuantIncomeCalendarController {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final QuantIncomeCalendarService demo;
    private final QuantIncomeCalendarService real;

    QuantIncomeCalendarController(
            @Qualifier("quantIncomeCalendarService") QuantIncomeCalendarService demo,
            @Qualifier("quantRealIncomeCalendarService") QuantIncomeCalendarService real) {
        this.demo = demo;
        this.real = real;
    }

    @GetMapping("/api/quant/live/income-calendar")
    JsonNode demoMonth(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                       @RequestParam(required = false) String month) {
        return demo.month(account, month == null ? YearMonth.from(ZonedDateTime.now(BEIJING)).toString() : month);
    }

    @GetMapping("/api/quant/live/income-calendar/day")
    JsonNode demoDay(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                     @RequestParam String date) {
        return demo.day(account, date);
    }

    @GetMapping("/api/quant/live/income-calendar/range")
    JsonNode demoRange(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                       @RequestParam String from, @RequestParam String to) {
        return demo.range(account, from, to);
    }

    @PostMapping("/api/quant/live/income-calendar/sync")
    JsonNode demoSync(@RequestHeader(value = "X-Paper-Account", required = false) String account) {
        return demo.sync(account);
    }

    @GetMapping("/api/quant/real/income-calendar")
    JsonNode realMonth(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                       @RequestParam(required = false) String month) {
        return real.month(account, month == null ? YearMonth.from(ZonedDateTime.now(BEIJING)).toString() : month);
    }

    @GetMapping("/api/quant/real/income-calendar/day")
    JsonNode realDay(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                     @RequestParam String date) {
        return real.day(account, date);
    }

    @GetMapping("/api/quant/real/income-calendar/range")
    JsonNode realRange(@RequestHeader(value = "X-Paper-Account", required = false) String account,
                       @RequestParam String from, @RequestParam String to) {
        return real.range(account, from, to);
    }

    @PostMapping("/api/quant/real/income-calendar/sync")
    JsonNode realSync(@RequestHeader(value = "X-Paper-Account", required = false) String account) {
        return real.sync(account);
    }
}
