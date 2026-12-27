package live.krikbuzz.auth;

/** Principal placed in the security context. */
public record AuthUser(Long id, String username, Role role) {}
