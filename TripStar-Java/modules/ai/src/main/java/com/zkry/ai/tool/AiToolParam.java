package com.zkry.ai.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 框架无关的 AI 工具参数描述注解。
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AiToolParam {

    /** 参数说明。 */
    String description() default "";

    /** 是否必填参数（默认 true）。 */
    boolean required() default true;
}
