package com.anectico.sdk

public class AnecticoConfigurationException internal constructor(
    message: String,
    cause: Throwable?,
) : IllegalStateException(message, cause)

public class AnecticoNotConfiguredException internal constructor(
    message: String,
) : IllegalStateException(message)
