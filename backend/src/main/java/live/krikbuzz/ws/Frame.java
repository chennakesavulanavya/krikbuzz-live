package live.krikbuzz.ws;

/** A ball already encoded once; the same instance is shared by every subscriber of the match. */
record Frame(long seq, String json) {}
