package com.anectico.sdk.okhttp

import com.anectico.sdk.Anectico
import com.anectico.sdk.AnecticoPropagation
import okhttp3.Interceptor
import okhttp3.Response

public class AnecticoInterceptor : Interceptor {
    public override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val builder = original.newBuilder()
        if (original.header("traceparent").isNullOrBlank()) {
            builder.header("traceparent", AnecticoPropagation.newTraceparent())
        }

        val distinctId = Anectico.distinctId.orEmpty()
        if (distinctId.isNotBlank()) {
            val existing = original.header("baggage")
            builder.header("baggage", AnecticoPropagation.baggageWithDistinctId(distinctId, existing))
        }
        return chain.proceed(builder.build())
    }
}
