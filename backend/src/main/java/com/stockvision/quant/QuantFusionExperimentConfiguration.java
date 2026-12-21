package com.stockvision.quant;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QuantFusionExperimentProperties.class)
class QuantFusionExperimentConfiguration {
}
