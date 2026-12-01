package dev.munia.android

internal data class Candidate(
    val id: String,
    val text: String,
    val consumes: Int,
    val source: String,
    val commitText: String = text,
    val rankTier: Int = 0,
    val learningId: String? = null,
)

internal data class Composition(
    val raw: String = "",
    val display: String = raw,
    val candidates: List<Candidate> = emptyList(),
)

internal sealed interface EngineKey {
    data class Insert(val text: String) : EngineKey
    data object Backspace : EngineKey
    data object Clear : EngineKey
    data class Select(val id: String) : EngineKey
    data class Literal(val trailing: String = "") : EngineKey
    data class Boundary(val trailing: String) : EngineKey
}

internal data class EngineCommit(val text: String, val candidateId: String? = null)
internal data class EngineResult(val composition: Composition, val commit: EngineCommit? = null)

internal fun interface InputEngine {
    fun handle(composition: Composition, key: EngineKey): EngineResult
}

internal object NoopEngine : InputEngine {
    override fun handle(composition: Composition, key: EngineKey) = when (key) {
        is EngineKey.Insert -> EngineResult(Composition(), EngineCommit(key.text))
        else -> EngineResult(composition)
    }
}

/** Code-based engines share editing and commit semantics, with lookup specific to the scheme. */
internal fun editCode(
    composition: Composition,
    key: EngineKey,
    lookup: (String) -> Composition,
): EngineResult = when (key) {
    is EngineKey.Insert -> EngineResult(lookup(composition.raw + key.text))
    EngineKey.Clear -> EngineResult(Composition())
    EngineKey.Backspace -> EngineResult(lookup(composition.raw.dropLast(1)))
    is EngineKey.Literal -> EngineResult(Composition(), EngineCommit(composition.raw + key.trailing))
    is EngineKey.Boundary -> {
        val first = composition.candidates.firstOrNull { it.consumes == composition.raw.length }
        EngineResult(Composition(), EngineCommit((first?.commitText ?: composition.raw) + key.trailing))
    }
    is EngineKey.Select -> {
        val candidate = composition.candidates.firstOrNull { it.id == key.id }
        if (candidate == null) EngineResult(composition)
        else EngineResult(
            lookup(composition.raw.drop(candidate.consumes)),
            EngineCommit(candidate.commitText, candidate.id),
        )
    }
}
