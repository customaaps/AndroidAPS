package app.aaps.plugins.source.sibionics

import app.aaps.core.keys.interfaces.NonPreferenceKey
import app.aaps.core.keys.interfaces.Preferences
import org.mockito.Mockito.mock

class FakePreferences {
    val store = mutableMapOf<String, String>()

    val prefs: Preferences = mock(Preferences::class.java) { invocation ->
        val key = invocation.arguments.firstOrNull() as? NonPreferenceKey
        when (invocation.method.name) {
            "get" -> {
                val fallback = key?.javaClass?.methods
                    ?.firstOrNull { it.name == "getDefaultValue" }
                    ?.invoke(key)
                store[key?.key] ?: fallback?.toString().orEmpty()
            }

            "put" -> {
                if (key != null) store[key.key] = invocation.arguments[1].toString()
                null
            }

            else -> null
        }
    }
}
