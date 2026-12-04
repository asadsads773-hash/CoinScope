package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** OKX 模拟盘委托通道。 */
@Service
public class OKXDemoGateway extends OkxTradingGateway {
    @Autowired
    public OKXDemoGateway(ObjectMapper mapper,
            @Value("${OKX_API_BASE_URL:https://openapi.okx.com}") String baseUrl,
            @Value("${OKX_DEMO_API_KEY:}") String apiKey,
            @Value("${OKX_DEMO_SECRET_KEY:}") String secretKey,
            @Value("${OKX_DEMO_PASSPHRASE:}") String passphrase,
            @Value("${coinscope.okx.http-proxy:}") String publicHttpProxy,
            @Value("${OKX_DEMO_HTTP_PROXY:}") String demoHttpProxy) {
        this(mapper, demoHttpClient(demoHttpProxy), publicHttpClient(publicHttpProxy), baseUrl,
                apiKey, secretKey, passphrase, Clock.systemUTC(), false);
    }

    public OKXDemoGateway(ObjectMapper mapper, String baseUrl, String apiKey, String secretKey,
            String passphrase, String publicHttpProxy) {
        this(mapper, baseUrl, apiKey, secretKey, passphrase, publicHttpProxy, "");
    }

    public OKXDemoGateway(ObjectMapper mapper, String baseUrl, String apiKey, String secretKey, String passphrase) {
        this(mapper, baseUrl, apiKey, secretKey, passphrase, "");
    }

    static HttpClient demoHttpClient(String configuredProxy) {
        return privateHttpClient(configuredProxy, "OKX_DEMO_HTTP_PROXY");
    }

    OKXDemoGateway(ObjectMapper mapper, HttpClient client, String baseUrl, String apiKey,
            String secretKey, String passphrase, Clock clock, boolean allowTestLoopback) {
        this(mapper, client, client, baseUrl, apiKey, secretKey, passphrase, clock, allowTestLoopback);
    }

    OKXDemoGateway(ObjectMapper mapper, HttpClient client, HttpClient publicClient, String baseUrl, String apiKey,
            String secretKey, String passphrase, Clock clock, boolean allowTestLoopback) {
        super(mapper, client, publicClient, baseUrl, apiKey, secretKey, passphrase, clock, allowTestLoopback, OkxTradingEnvironment.DEMO);
    }
}
