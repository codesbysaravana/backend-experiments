package org.example.handlers;

import java.nio.charset.StandardCharsets;

import org.example.dto.PaymentRequestDto;
import org.example.router.RouteHandler;
import org.example.services.PaymentService;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

public class PaymentHandler implements RouteHandler {

    private final PaymentService paymentService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public PaymentHandler(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @Override
    public void handle(ChannelHandlerContext ctx, FullHttpRequest req) throws Exception {
        // Read JSON body
        String body = req.content().toString(StandardCharsets.UTF_8);
        if (body.isBlank()) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "{\"error\": \"Empty request body\"}");
            return;
        }

        PaymentRequestDto dto;
        try {
            dto = objectMapper.readValue(body, PaymentRequestDto.class);
        } catch (Exception e) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "{\"error\": \"Invalid JSON payload\"}");
            return;
        }

        // Support Idempotency-Key from either HTTP Header OR the JSON body
        String idempotencyKey = req.headers().get("Idempotency-Key");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            idempotencyKey = dto.idempotencyKey();
        }

        // Basic payload validation
        if (dto.userId() == null || dto.userId().isBlank()) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "{\"error\": \"userId is required\"}");
            return;
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "{\"error\": \"Idempotency-Key is required (in header or body)\"}");
            return;
        }
        if (dto.amount() <= 0) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "{\"error\": \"amount must be greater than 0\"}");
            return;
        }

        String currency = (dto.currency() != null && !dto.currency().isBlank()) ? dto.currency() : "usd";

        // Call the service (already executing inside a Java 21 Virtual Thread via DispatcherHandler!)
        String jsonResult = paymentService.processPayment(dto.userId(), idempotencyKey, dto.amount(), currency);

        sendResponse(ctx, HttpResponseStatus.OK, jsonResult);
    }

    private void sendResponse(ChannelHandlerContext ctx, HttpResponseStatus status, String json) {
        FullHttpResponse res = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.copiedBuffer(json, StandardCharsets.UTF_8)
        );
        res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        res.headers().set(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
        ctx.writeAndFlush(res);
    }
}
