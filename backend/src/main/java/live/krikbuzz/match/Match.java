package live.krikbuzz.match;

import jakarta.persistence.*;

@Entity
@Table(name = "matches")
public class Match {
    @Id private String id;
    @Column(name = "team_a", nullable = false) private String teamA;
    @Column(name = "team_b", nullable = false) private String teamB;
    @Column(name = "overs_limit", nullable = false) private int oversLimit;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private MatchStatus status;
    @Column(name = "last_seq", nullable = false) private long lastSeq;

    protected Match() {}
    public Match(String id, String teamA, String teamB, int oversLimit) {
        this.id = id; this.teamA = teamA; this.teamB = teamB; this.oversLimit = oversLimit; this.status = MatchStatus.LIVE;
    }
    public String getId() { return id; }
    public String getTeamA() { return teamA; }
    public String getTeamB() { return teamB; }
    public int getOversLimit() { return oversLimit; }
    public MatchStatus getStatus() { return status; }
    public long getLastSeq() { return lastSeq; }
    /** Allocates the next sequence number. Caller must hold the row lock (see MatchRepository#lockById). */
    long nextSeq() { return ++lastSeq; }
}
