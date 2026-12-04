package com.stockvision.jin10;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 金十行情对外接口。与 OKX 的 /api/crypto/* 并列，不改动原有加密行情契约：
 * 金十代码形如 XAUUSD.GOODS / EURUSD.NY$，无法套用 OKX 的 instId 规则。
 */
@RestController
@RequestMapping("/api/jin10")
public class Jin10MarketController {
    private final Jin10MarketService marketService;
    public Jin10MarketController(Jin10MarketService marketService) {
        this.marketService = marketService;
    }

    /** 已缓存的实时报价；不传 codes 时返回全部已订阅品种。 */
    @GetMapping("/quotes")
    public Map<String, Object> quotes(@RequestParam(required = false) String codes) {
        return marketService.quotes(codes);
    }

    /** 行情墙品种清单（代码 + 分组），用于前端展示可选品种。 */
    @GetMapping("/instruments")
    public List<Jin10MarketService.Instrument> instruments() {
        return marketService.instruments();
    }

    /** 网关连接与鉴权状态，便于排查密钥失效。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        return marketService.status();
    }

}
