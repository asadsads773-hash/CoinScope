package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import java.lang.reflect.Method;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.stereotype.Component;

/**
 * Keeps item 28B buildable while item 29 is absent or being replaced, while still
 * reading only a server-side forward validation/acceptance bean. It never fabricates
 * a report; missing beans or methods return null and callers fail closed.
 */
@Component
class QuantForwardEvidenceBridge implements QuantStrategyForwardEvidenceSource {
    private final ConfigurableListableBeanFactory beans;

    QuantForwardEvidenceBridge(ApplicationContext context) {
        this.beans = ((ConfigurableApplicationContext) context).getBeanFactory();
    }

    @Override
    public JsonNode report(String observationId) {
        if (observationId == null || observationId.isBlank()) return null;
        for (String name : beans.getBeanDefinitionNames()) {
            String className = beans.getBeanDefinition(name).getBeanClassName();
            if (className == null || !(className.contains("ForwardValidation")
                    || className.contains("ForwardAcceptance"))) continue;
            if (className.endsWith("Controller") || className.endsWith("Worker")
                    || className.endsWith("Bridge") || className.endsWith("Properties")
                    || className.endsWith("Schema")) continue;
            try {
                Class<?> type = Class.forName(className);
                Method report = null;
                for (Method method : type.getDeclaredMethods()) {
                    if ("report".equals(method.getName()) && method.getParameterCount() == 1
                            && method.getParameterTypes()[0] == String.class
                            && JsonNode.class.isAssignableFrom(method.getReturnType())) {
                        report = method;
                        break;
                    }
                }
                if (report == null) continue;
                report.trySetAccessible();
                Object value = report.invoke(beans.getBean(name), observationId);
                return value instanceof JsonNode json ? json : null;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }
}
