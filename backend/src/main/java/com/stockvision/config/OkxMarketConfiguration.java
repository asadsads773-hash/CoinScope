package com.stockvision.config;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class OkxMarketConfiguration {
    @Bean
    RestClient okxRestClient(
            RestClient.Builder builder,
            @Value("${coinscope.okx.base-url}") String baseUrl,
            @Value("${coinscope.okx.timeout:8s}") Duration timeout,
            @Value("${coinscope.okx.http-proxy:}") String httpProxy) {
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);
        Proxy proxy = parseHttpProxy(httpProxy);
        if (proxy != null) {
            requestFactory.setProxy(proxy);
        }
        return builder.baseUrl(baseUrl).requestFactory(requestFactory).build();
    }

    public static Proxy parseHttpProxy(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException exception) {
            throw invalidHttpProxy();
        }
        if (!"http".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
            throw invalidHttpProxy();
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(uri.getHost(), uri.getPort()));
    }

    private static IllegalArgumentException invalidHttpProxy() {
        return new IllegalArgumentException(
                "OKX_HTTP_PROXY must be an HTTP proxy URL in the form http://host:port without credentials, path, query or fragment");
    }
}
