package live.krikbuzz.match;

public enum ExtraType {
    WIDE(false), NO_BALL(false), BYE(true), LEG_BYE(true);
    private final boolean legalDelivery;
    ExtraType(boolean legalDelivery) { this.legalDelivery = legalDelivery; }
    /** Wides and no-balls are re-bowled and do not count towards the six balls of an over. */
    public boolean isLegalDelivery() { return legalDelivery; }
}
