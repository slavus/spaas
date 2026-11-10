package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.compose.Violation;

/** {@code warnings}: upozorenja koja nisu spriječila spremanje (npr. DNS vlastite domene). */
public record SaveResponse(String commit, boolean applied, String applyError, List<Violation> warnings) {

    public static SaveResponse of(ChangeResult r) {
        return new SaveResponse(r.commit(), r.applied(), r.applyError(), r.warnings());
    }
}
