package dev.dertyp.services.oidc

import java.text.Normalizer

private val hiddenCharacters = Regex("""[\p{C}\p{Zl}\p{Zp}]""")
private val refusedInAccountNames = Regex("""[\p{C}\p{Zl}\p{Zp}[\p{Zs}&&[^ ]]]""")

private fun compatible(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC).trim()

fun String.withoutHiddenCharacters(): String = replace(hiddenCharacters, "").trim()

fun accountNameOf(claim: String): String? = compatible(claim)
    .takeUnless { it.isEmpty() || it.length > OidcIdentity.MAX_LENGTH || refusedInAccountNames.containsMatchIn(it) }

fun isSameAccountName(first: String, second: String): Boolean =
    compatible(first).equals(compatible(second), ignoreCase = true)
