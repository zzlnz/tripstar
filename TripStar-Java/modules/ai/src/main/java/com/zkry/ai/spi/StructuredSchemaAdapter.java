package com.zkry.ai.spi;

import org.springframework.core.ParameterizedTypeReference;

/**
 * 结构化 JSON Schema 与反序列化适配 SPI（隔离 Spring AI {@code BeanOutputConverter}）。
 */
public interface StructuredSchemaAdapter {

    <T> String format(Class<T> type);

    <T> String format(ParameterizedTypeReference<T> type);

    <T> T convert(String json, Class<T> type);

    <T> T convert(String json, ParameterizedTypeReference<T> type);
}
