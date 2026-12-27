package live.krikbuzz.match;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "balls")
public class Ball {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "match_id", nullable = false) private String matchId;
    @Column(nullable = false) private long seq;
    @Column(nullable = false) private int innings;
    @Column(name = "over_no", nullable = false) private int overNo;
    @Column(name = "ball_in_over", nullable = false) private int ballInOver;
    @Column(nullable = false) private boolean legal;
    @Column(nullable = false) private String batter;
    @Column(nullable = false) private String bowler;
    @Column(name = "runs_bat", nullable = false) private int runsBat;
    @Enumerated(EnumType.STRING) @Column(name = "extra_type") private ExtraType extraType;
    @Column(name = "extra_runs", nullable = false) private int extraRuns;
    @Column(nullable = false) private boolean wicket;
    @Enumerated(EnumType.STRING) @Column(name = "wicket_kind") private WicketKind wicketKind;
    private String commentary;
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false) private Instant createdAt;

    protected Ball() {}
    Ball(String matchId, long seq, int innings, int overNo, int ballInOver, boolean legal, BallInput in) {
        this.matchId = matchId; this.seq = seq; this.innings = innings; this.overNo = overNo; this.ballInOver = ballInOver;
        this.legal = legal; this.batter = in.batter().trim(); this.bowler = in.bowler().trim();
        this.runsBat = in.runsBatOrZero(); this.extraType = in.extraType(); this.extraRuns = in.extraRunsOrZero();
        this.wicket = in.wicketOrFalse(); this.wicketKind = in.wicketKind(); this.commentary = in.commentary();
    }
    public Long getId() { return id; }
    public String getMatchId() { return matchId; }
    public long getSeq() { return seq; }
    public int getInnings() { return innings; }
    public int getOverNo() { return overNo; }
    public int getBallInOver() { return ballInOver; }
    public boolean isLegal() { return legal; }
    public String getBatter() { return batter; }
    public String getBowler() { return bowler; }
    public int getRunsBat() { return runsBat; }
    public ExtraType getExtraType() { return extraType; }
    public int getExtraRuns() { return extraRuns; }
    public boolean isWicket() { return wicket; }
    public WicketKind getWicketKind() { return wicketKind; }
    public String getCommentary() { return commentary; }
    public int totalRuns() { return runsBat + extraRuns; }
}
