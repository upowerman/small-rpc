package io.github.upowerman.spring.boot;

import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.filter.RpcFilter;
import io.github.upowerman.core.spi.SpiLoader;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ClassUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义 {@link Filter} 收集与排序助手：
 * <ol>
 *   <li>从 Spring 容器收集实现 {@link Filter} 且标注 {@link RpcFilter}（解包代理类）且
 *       {@link RpcFilter#side()} 匹配目标侧（{@code CONSUMER}/{@code BOTH} 或 {@code PROVIDER}/{@code BOTH}）的 Bean；</li>
 *   <li>按 YAML 配置的 SPI 扩展名列表通过 {@link SpiLoader#of(Class)} 加载 Filter（非法扩展名启动期大声失败）；</li>
 *   <li>按对象引用去重后，按有效 order 升序稳定排序（{@link RpcFilter#order()} 非 0 优先，否则取 {@link Filter#order()}）。</li>
 * </ol>
 */
final class FilterSupport {

    private FilterSupport() {
    }

    static List<Filter> collect(ListableBeanFactory beanFactory,
                                List<String> spiNames,
                                RpcFilter.Side targetSide) {
        if (targetSide == null || targetSide == RpcFilter.Side.BOTH) {
            throw new IllegalArgumentException("targetSide must be CONSUMER or PROVIDER: " + targetSide);
        }
        IdentityHashMap<Filter, Boolean> seen = new IdentityHashMap<Filter, Boolean>();
        List<OrderedFilter> collected = new ArrayList<OrderedFilter>();

        if (beanFactory != null) {
            Map<String, Filter> beans = beanFactory.getBeansOfType(Filter.class);
            for (Filter bean : beans.values()) {
                if (bean == null) {
                    continue;
                }
                RpcFilter annotation = findRpcFilterAnnotation(bean);
                if (annotation == null || !matchesSide(annotation.side(), targetSide)) {
                    continue;
                }
                if (seen.put(bean, Boolean.TRUE) == null) {
                    collected.add(new OrderedFilter(bean, effectiveOrder(bean, annotation)));
                }
            }
        }

        if (spiNames != null && !spiNames.isEmpty()) {
            SpiLoader<Filter> loader = SpiLoader.of(Filter.class);
            for (String rawName : spiNames) {
                String name = rawName == null ? "" : rawName.trim();
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("small-rpc filter SPI name must not be blank");
                }
                Filter spiFilter = loader.getExtension(name);
                if (seen.put(spiFilter, Boolean.TRUE) == null) {
                    RpcFilter annotation = findRpcFilterAnnotation(spiFilter);
                    collected.add(new OrderedFilter(spiFilter, effectiveOrder(spiFilter, annotation)));
                }
            }
        }

        if (collected.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.sort(collected, new Comparator<OrderedFilter>() {
            @Override
            public int compare(OrderedFilter a, OrderedFilter b) {
                return Integer.compare(a.order, b.order);
            }
        });
        List<Filter> result = new ArrayList<Filter>(collected.size());
        for (OrderedFilter entry : collected) {
            result.add(entry.filter);
        }
        return Collections.unmodifiableList(result);
    }

    private static RpcFilter findRpcFilterAnnotation(Filter filter) {
        Class<?> userClass = ClassUtils.getUserClass(filter);
        return AnnotationUtils.findAnnotation(userClass, RpcFilter.class);
    }

    private static boolean matchesSide(RpcFilter.Side declared, RpcFilter.Side targetSide) {
        return declared == RpcFilter.Side.BOTH || declared == targetSide;
    }

    private static int effectiveOrder(Filter filter, RpcFilter annotation) {
        if (annotation != null && annotation.order() != 0) {
            return annotation.order();
        }
        return filter.order();
    }

    private static final class OrderedFilter {
        final Filter filter;
        final int order;

        OrderedFilter(Filter filter, int order) {
            this.filter = filter;
            this.order = order;
        }
    }
}
