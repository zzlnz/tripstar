package com.zkry.ai.adapter.springai;

import com.zkry.ai.spi.StructuredSchemaAdapter;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

/**
 * 基于 Spring AI {@link BeanOutputConverter} 的结构化 Schema 适配器实现（带缓存）。
 */
@Component
public class SpringAiBeanOutputAdapter implements StructuredSchemaAdapter {

    private final ConcurrentHashMap<Class<?>, String> formatCache = new ConcurrentHashMap<>();

    @Override
    public <T> String format(Class<T> type) {
        return formatCache.computeIfAbsent(type, t -> new BeanOutputConverter<>(t).getFormat());
    }

    @Override
    public <T> String format(ParameterizedTypeReference<T> type) {
        return new BeanOutputConverter<>(type).getFormat();
    }

    @Override
    public <T> T convert(String json, Class<T> type) {
        return new BeanOutputConverter<>(type).convert(json);
    }

    @Override
    public <T> T convert(String json, ParameterizedTypeReference<T> type) {
        return new BeanOutputConverter<>(type).convert(json);
    }
}
