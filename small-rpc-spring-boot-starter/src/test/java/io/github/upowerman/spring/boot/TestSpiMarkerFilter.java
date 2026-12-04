package io.github.upowerman.spring.boot;

import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.result.Result;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/** 测试用 SPI Filter（在 src/test/resources/META-INF/small-rpc/io.github.upowerman.core.filter.Filter 登记） */
public class TestSpiMarkerFilter implements Filter {

    public static final List<String> EVENTS = new CopyOnWriteArrayList<String>();

    @Override
    public int order() {
        return 50;
    }

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        EVENTS.add("spi:" + invocation.serviceName() + "#" + invocation.methodName());
        return next.invoke(invocation);
    }
}
