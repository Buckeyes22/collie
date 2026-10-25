package com.lateapex.collie.network

import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Connection
import java.io.IOException
import java.util.UUID
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/** The shared legacy/candidate bootstrap branch grants only a typed unauthenticated refusal. */
internal object NativeBootstrapRequests {
    fun prepare(request: Request, connection: Connection, admission: NativeBootstrapAdmission, cancelled: Boolean): Request {
        if (!admission.matches(request, connection) || cancelled) throw IOException("Invalid native bootstrap")
        val requestId = UUID.randomUUID().toString()
        return request.newBuilder().removeHeader("Authorization").removeHeader("Collie-Proxy-Authorization")
            .removeHeader("DPoP").removeHeader("Cookie").header("X-Collie-Native-Request-Id", requestId)
            .tag(NativeIngressEvidence::class.java, NativeIngressEvidence(requestId, connection.origin.value, -1)).build()
    }
}

/** Attach only to the clean shared base: no saved coordinator, actor or gateway cookie is eligible. */
internal class NativeBootstrapInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val candidate = request.tag(Connection::class.java) ?: throw IOException("Missing bootstrap candidate")
        val admission = request.tag(NativeBootstrapAdmission::class.java) ?: throw IOException("Missing bootstrap admission")
        if (request.tag(ScopedReadContext::class.java) != null) throw IOException("Saved actor is not bootstrap authority")
        return chain.proceed(NativeBootstrapRequests.prepare(request, candidate, admission, chain.call().isCanceled()))
    }
}
