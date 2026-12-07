package homer.app.runners

/**
 * A transferred tar exceeded a bound: the pack budget, the decompressed-byte or entry cap, or a
 * recorded-path cap. Not a `HomerException`: the sealed hierarchy lives in `:app` (ADR-0119), and
 * `:app` maps this to the same `413` its own transfer refusal answers.
 */
class TransferTooLargeException(
    message: String,
) : Exception(message) {
    constructor(maxBytes: Long) : this("Transfer exceeds the domain limit of $maxBytes bytes")
}
