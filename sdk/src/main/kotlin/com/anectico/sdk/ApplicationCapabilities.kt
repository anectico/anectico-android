package com.anectico.sdk

internal class ApplicationCapabilities(
    delivery: DeliveryConfiguration,
    analytics: AnalyticsClient,
    session: SessionManager,
    environment: String,
    exposureEnabled: Boolean,
) : AutoCloseable {
    private val transport = HttpApplicationTransport()
    val flags = FlagsClient(delivery, analytics, transport, exposureEnabled = exposureEnabled)
    val surveys = SurveysClient(delivery, analytics, transport, session::peekSessionId, { environment })

    fun invalidate() {
        flags.boundaryChanged()
        surveys.invalidate()
    }

    override fun close() {
        flags.close()
        surveys.close()
        transport.close()
    }
}
