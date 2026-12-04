package io.github.upowerman.core.filter;

import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.spi.Spi;

import java.util.concurrent.CompletableFuture;

/**
 * 横切逻辑过滤器，装饰器模式串成责任链
 */
@Spi
public interface Filter {

    CompletableFuture<Result> invoke(Invoker next, Invocation invocation);

    /** 执行顺序，值越小越靠外（越先进入、越后退出），默认 0 */
    default int order() {
        return 0;
    }
}