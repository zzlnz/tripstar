package com.zkry.ai.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 框架无关的 AI Function Calling 工具方法声明注解。
 *
 * <p>业务模块仅依赖本注解而不直接依赖 Spring AI 的 {@code @Tool}，
 * 具体的 {@code ToolCallback} 适配统一收口在 {@code com.zkry.ai.adapter.springai.AiToolCallbackBridge}。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AiTool {

    /** 工具名称；留空时默认使用方法名。 */
    String name() default "";

    /** 工具用途说明，暴露给 LLM 作为函数调用描述。 */
    String description() default "";
}
