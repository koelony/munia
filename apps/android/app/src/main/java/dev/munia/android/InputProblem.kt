package dev.munia.android

/** Carry a resource through validation without retaining a screen or exposing exception messages. */
internal class InputProblem(val text: Int) : IllegalArgumentException()

internal fun requireInput(valid: Boolean, text: Int) {
    if (!valid) throw InputProblem(text)
}
