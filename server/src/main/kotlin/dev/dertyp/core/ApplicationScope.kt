@file:OptIn(ExperimentalSerializationApi::class)

package dev.dertyp.core

import dev.dertyp.serializers.AppCbor
import dev.dertyp.serializers.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.ExperimentalSerializationApi

object ApplicationScope {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val json = AppJson
    val cbor = AppCbor
}
