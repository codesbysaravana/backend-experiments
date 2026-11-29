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
        // 1. Bot & Abuse Protection (Rate limiting: max 10 requests per 60s per user)
        if (redisRepo.isRateLimited(userId, 10, 60)) {
            return "{\"error\": \"RATE_LIMIT_EXCEEDED\"}";
        }

        // 2. Generate our unique Fencing Lock Token for this thread
        String lockToken = UUID.randomUUID().toString();

        // 3. Try to acquire the idempotency lock in Redis (2-minute lock)
        var result = redisRepo.tryAcquire(userId, idempotencyKey, lockToken, 120);

        // 4. Handle states:
        if (result.status() == RedisRepository.IdempotencyResult.Status.COMPLETED) {
            // Instant response from cache! No Stripe call, zero extra charges
            return result.cachedResponse();
        }

        if (result.status() == RedisRepository.IdempotencyResult.Status.IN_PROGRESS) {
            return "{\"status\": \"IN_PROGRESS\", \"message\": \"Payment is already processing\"}";
        }

        // 5. Status is ACQUIRED: Call Stripe!
        PaymentIntentCreateParams params = PaymentIntentCreateParams.builder()
                .setAmount(amountInCents)
                .setCurrency(currency)
                .setAutomaticPaymentMethods(
                        PaymentIntentCreateParams.AutomaticPaymentMethods.builder().setEnabled(true).build()
                )
                .build();

        // Pass Stripe's native idempotency key (Double-Shield)
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(userId + ":" + idempotencyKey)
                .build();

        PaymentIntent intent = PaymentIntent.create(params, options);

        // 6. Format JSON response
        Map<String, Object> resp = Map.of(
                "status", intent.getStatus(),
                "paymentIntentId", intent.getId(),
                "clientSecret", intent.getClientSecret() != null ? intent.getClientSecret() : ""
        );
        String responseJson = objectMapper.writeValueAsString(resp);

        // 7. Atomic Fencing Complete: Only save if our lockToken is still the owner!
        boolean saved = redisRepo.saveCompletedSafe(userId, idempotencyKey, lockToken, responseJson, 86400);
        if (!saved) {
            System.err.println("Warning: Lock expired before completion. Fenced out from overwriting Redis!");
        }

        return responseJson;
    }
}
