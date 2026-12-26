package org.agent.handler;

import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.util.CharsetUtil;

import org.agent.services.OpenAiService;
import org.agent.router.RouteHandler;
import org.agent.http.HttpResponseWriter;

public class ChatHandler implements RouteHandler {
    private static final Logger LOGGER = Logger.getLogger(ChatHandler.class.getName());
    private static final String TEXT_CONTENT_TYPE = "text/plain; charset=UTF-8";
    private static final String JSON_CONTENT_TYPE = "application/json; charset=UTF-8";

    private final ObjectMapper mapper;
    private final OpenAiService openai;
    
    public ChatHandler(ObjectMapper mapper, OpenAiService openai) {
        this.mapper = mapper;
        this.openai = openai;
    }

    @Override
    public void handle(ChannelHandlerContext ctx, FullHttpRequest req) throws Exception {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        JsonNode payload;
        try {
            payload = mapper.readTree(req.content().toString(CharsetUtil.UTF_8));
        } catch (JsonProcessingException e) {
            HttpResponseWriter.sendResponse(
                    ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, TEXT_CONTENT_TYPE,
                    "Invalid JSON\n".getBytes(CharsetUtil.UTF_8));
            return;
        }

        JsonNode messageNode = payload == null ? null : payload.get("message");
        if (messageNode == null || !messageNode.isTextual() || messageNode.asText().isBlank()) {
            HttpResponseWriter.sendResponse(
                    ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, TEXT_CONTENT_TYPE,
                    "Request body must contain a non-empty string 'message'\n"
                            .getBytes(CharsetUtil.UTF_8));
            return;
        }

        String message = messageNode.asText();
        openai.complete(message).whenComplete((answer, error) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }

                    if (error != null) {
                        Throwable cause = error instanceof CompletionException && error.getCause() != null
                                ? error.getCause()
                                : error;
                        LOGGER.log(Level.SEVERE, "OpenAI request failed", cause);
                        HttpResponseWriter.sendResponse(
                                ctx, keepAlive, HttpResponseStatus.BAD_GATEWAY, TEXT_CONTENT_TYPE,
                                "The language service could not complete the request\n"
                                        .getBytes(CharsetUtil.UTF_8));
                        return;
                    }

                    try {
                        byte[] responseBody = mapper.writeValueAsBytes(Map.of("response", answer));
                        HttpResponseWriter.sendResponse(
                                ctx, keepAlive, HttpResponseStatus.OK, JSON_CONTENT_TYPE, responseBody);
                    } catch (JsonProcessingException e) {
                        LOGGER.log(Level.SEVERE, "Could not serialize chat response", e);
                        HttpResponseWriter.sendResponse(
                                ctx, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR, TEXT_CONTENT_TYPE,
                                "Could not create response\n".getBytes(CharsetUtil.UTF_8));
                    }
                }));
    }
}
