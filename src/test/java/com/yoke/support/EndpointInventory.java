package com.yoke.support;

import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.NonNull;

import org.springframework.boot.webmvc.autoconfigure.error.BasicErrorController;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.handler.AbstractHandlerMethodMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/**
 * 枚举应用上下文里所有对外的 HTTP 映射，格式是「方法 路径」。
 *
 * <p>覆盖两类映射：{@link AbstractHandlerMethodMapping}（控制器方法，Actuator 端点也是这一类的子类）和
 * {@link SimpleUrlHandlerMapping}（静态资源等按 URL 模式映射的处理器）。
 * 用来写「端点清单必须精确等于约定」的回归测试，任何 starter 悄悄多出来的入口都会被看到。
 */
public final class EndpointInventory {

    private EndpointInventory() {
    }

    /**
     * 控制器方法映射，只排除 Boot 自带的 {@link BasicErrorController}（按全限定类型匹配，防止同名业务控制器被误滤；
     * 它只服务于错误转发，不是业务入口）。用户控制器哪怕映射到 /error 也会被列出来。
     */
    public static @NonNull Set<String> handlerMethods(@NonNull ApplicationContext context) {
        Set<String> result = new TreeSet<>();
        for (AbstractHandlerMethodMapping<?> mapping : context.getBeansOfType(AbstractHandlerMethodMapping.class).values()) {
            for (var entry : mapping.getHandlerMethods().entrySet()) {
                boolean bootErrorController = BasicErrorController.class.equals(entry.getValue().getBeanType());
                if (bootErrorController) {
                    continue;
                }
                if (entry.getKey() instanceof RequestMappingInfo info) {
                    Set<String> methods = new TreeSet<>();
                    info.getMethodsCondition().getMethods().forEach(method -> methods.add(method.name()));
                    String verb = methods.isEmpty() ? "ANY" : String.join("|", methods);
                    for (String path : info.getPatternValues()) {
                        result.add(verb + " " + path);
                    }
                } else {
                    result.add("OTHER " + entry.getKey());
                }
            }
        }
        return result;
    }

    /** 按 URL 模式映射的处理器（静态资源等）。 */
    public static @NonNull Set<String> urlMappings(@NonNull ApplicationContext context) {
        Set<String> result = new TreeSet<>();
        for (SimpleUrlHandlerMapping mapping : context.getBeansOfType(SimpleUrlHandlerMapping.class).values()) {
            result.addAll(mapping.getUrlMap().keySet());
        }
        return result;
    }
}
