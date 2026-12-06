package org.example.services;

import java.util.Map;
import java.util.UUID;

import org.example.config.Config;
import org.example.repository.RedisRepository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.Stripe;
import com.stripe.model.PaymentIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCreateParams;

public class PaymentService {

    private final RedisRepository redisRepo;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public PaymentService(RedisRepository redisRepo) {
        this.redisRepo = redisRepo;
        Stripe.apiKey = Config.STRIPE_SECRET_KEY;
    }

    public String processPayment(String userId, String idempotencyKey, long amountInCents, String currency) throws Exception {
        if (redisRepo.isRateLimited(userId, 10, 60)) {
            return "{\"error\": \"RATE_LIMIT_EXCEEDED\"}";
        }

        String lockToken = UUID.randomUUID().toString(); //unique fencing token

        var result = redisRepo.tryAcquire(userId, idempotencyKey, lockToken, 120); ///try acquire 2 mins lock with lua script

        if (result.status() == RedisRepository.IdempotencyResult.Status.COMPLETED) {
            return result.cachedResponse(); //response with cached Reposne
        }

        if (result.status() == RedisRepository.IdempotencyResult.Status.IN_PROGRESS) {
            return "{\"status\": \"IN_PROGRESS\", \"message\": \"Payment is already processing\"}";
        }

        PaymentIntentCreateParams params = PaymentIntentCreateParams.builder()
                .setAmount(amountInCents)
                .setCurrency(currency)
                .setAutomaticPaymentMethods(
                        PaymentIntentCreateParams.AutomaticPaymentMethods.builder().setEnabled(true).build()
                )
                .build();

        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(userId + ":" + idempotencyKey)
                .build();

        PaymentIntent intent = PaymentIntent.create(params, options);

        Map<String, Object> resp = Map.of(
                "status", intent.getStatus(),
                "paymentIntentId", intent.getId(),
                "clientSecret", intent.getClientSecret() != null ? intent.getClientSecret() : ""
        );
        String responseJson = objectMapper.writeValueAsString(resp);

        //fence only finished
        boolean saved = redisRepo.saveCompletedSafe(userId, idempotencyKey, lockToken, responseJson, 86400);
        if (!saved) {
            System.err.println("Warning: Lock expired before completion. Fenced out from overwriting Redis!");
        }

        return responseJson;
    }
}
