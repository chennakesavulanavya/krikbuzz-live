package live.krikbuzz.match;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BallRepository extends JpaRepository<Ball, Long> {
    List<Ball> findByMatchIdAndSeqGreaterThanOrderBySeqAsc(String matchId, long seq, Pageable page);

    @Query("select max(b.innings) from Ball b where b.matchId = :m")
    Optional<Integer> latestInnings(@Param("m") String matchId);

    /** Empty list if the innings has no balls (aggregates over zero rows are not returned with GROUP BY). */
    @Query("""
            select new live.krikbuzz.match.InningsTotals(b.innings,
                   sum(b.runsBat + b.extraRuns),
                   sum(case when b.legal = true then 1L else 0L end),
                   sum(case when b.wicket = true then 1L else 0L end))
            from Ball b where b.matchId = :m and b.innings = :i group by b.innings""")
    List<InningsTotals> totals(@Param("m") String matchId, @Param("i") int innings);
}
