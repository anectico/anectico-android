package com.anectico.sdk

internal object ApiKey {
    private val FORMAT = Regex("^an_[a-z]{2}[0-9]?_[A-Za-z0-9]{43}$")

    fun isValid(key: String): Boolean = FORMAT.matches(key)
}
