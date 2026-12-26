package org.agent.router;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ConcurrentHashMap;

import io.netty.handler.codec.http.HttpMethod;

public class Route {
    private record RouteKey(HttpMethod method, String path) {}

    private final Map<RouteKey, RouteHandler> routes = new ConcurrentHashMap<>();
    private final Map<String, Set<HttpMethod>> methodsByPath = new ConcurrentHashMap<>();
    
    public void addRoute(HttpMethod method, String path, RouteHandler handler) {
        routes.put(new RouteKey(method, path), handler);
        methodsByPath.computeIfAbsent(path, ignored -> ConcurrentHashMap.newKeySet()).add(method);
    }

    public RouteHandler getRoute(HttpMethod method, String path) {
        return routes.get(new RouteKey(method, path));
    }

    public boolean hasPath(String path) {
        return methodsByPath.containsKey(path);
    }

    public String allowedMethods(String path) {
        Set<HttpMethod> methods = methodsByPath.get(path);
        if (methods == null) {
            return "";
        }
        return methods.stream()
                .map(HttpMethod::name)
                .sorted()
                .collect(Collectors.joining(", "));
    }
}
