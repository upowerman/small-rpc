package io.github.upowerman.core.filter;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明自定义 {@link Filter} 的生效侧（消费端 / 服务端 / 双端）与链内排序权重。
 * <p>
 * {@code order} 值越小越靠外（越先进入、越后退出），默认 0。
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface RpcFilter {

    /** Filter 挂载侧 */
    enum Side {
        CONSUMER,
        PROVIDER,
        BOTH
    }

    /** 生效侧，默认消费端 */
    Side side() default Side.CONSUMER;

    /** 排序权重，值越小越靠外 */
    int order() default 0;
}
