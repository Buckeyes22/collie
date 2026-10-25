package com.lateapex.collie.network

import java.lang.reflect.Proxy

/** Explicit response-only default for UI/unit fakes; never a transport or owner fixture. */
internal val UnavailableFixtureApi: CollieApi = CollieApi::class.java.cast(Proxy.newProxyInstance(
    CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
) { proxy, method, arguments ->
    when (method.name) {
        "toString" -> "UnavailableFixtureApi"
        "hashCode" -> System.identityHashCode(proxy)
        "equals" -> proxy === arguments?.firstOrNull()
        else -> ApiResult.Failure(ApiFailure.Network("No controlled response was supplied"))
    }
})
