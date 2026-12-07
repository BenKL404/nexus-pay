package tg.nexuspay.reconciliation;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tg.nexuspay.provider.ProviderCode;

/** Les sources de relevés disponibles, indexées par opérateur. Refuse deux sources pour le même opérateur. */
@Component
public class RelevesOperateurs {

    private final Map<ProviderCode, ReleveOperateur> parOperateur = new EnumMap<>(ProviderCode.class);

    public RelevesOperateurs(List<ReleveOperateur> sources) {
        for (ReleveOperateur s : sources) {
            if (parOperateur.putIfAbsent(s.code(), s) != null) {
                throw new IllegalStateException("Deux sources de relevés pour " + s.code());
            }
        }
    }

    public Optional<ReleveOperateur> pour(ProviderCode code) {
        return Optional.ofNullable(parOperateur.get(code));
    }
}
