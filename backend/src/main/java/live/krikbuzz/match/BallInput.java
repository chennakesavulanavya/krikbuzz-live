package live.krikbuzz.match;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Request body for recording a delivery. innings is optional (defaults to the current innings). */
public record BallInput(
        @Min(1) Integer innings,
        @NotBlank @Size(max = 60) String batter,
        @NotBlank @Size(max = 60) String bowler,
        @Min(0) @Max(7) Integer runsBat,
        ExtraType extraType,
        @Min(0) @Max(10) Integer extraRuns,
        Boolean wicket,
        WicketKind wicketKind,
        @Size(max = 1000) String commentary) {
    int runsBatOrZero() { return runsBat == null ? 0 : runsBat; }
    int extraRunsOrZero() { return extraRuns == null ? 0 : extraRuns; }
    boolean wicketOrFalse() { return wicket != null && wicket; }
}
