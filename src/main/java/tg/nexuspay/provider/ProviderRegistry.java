package tg.nexuspay.provider;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;

@Component
public class ProviderRegistry {

    private final Map<ProviderCode, PaymentProvider> providers = new EnumMap<>(ProviderCode.class);

    /**
     * Refuse de démarrer si deux adaptateurs déclarent le même opérateur. Sans ce contrôle, le second
     * écraserait le premier dans la map, et l'application appellerait en silence le simulateur au lieu
     * du vrai opérateur — ou l'inverse — selon l'ordre de création des beans.
     */
    public ProviderRegistry(List<PaymentProvider> all) {
        for (PaymentProvider p : all) {
            PaymentProvider precedent = providers.putIfAbsent(p.code(), p);
            if (precedent != null) {
                throw new IllegalStateException("Deux adaptateurs pour " + p.code() + " : "
                        + precedent.getClass().getSimpleName() + " et " + p.getClass().getSimpleName());
            }
        }
    }

    public PaymentProvider get(ProviderCode code) {
        PaymentProvider provider = providers.get(code);
        if (provider == null) {
            throw new BusinessException(new BusinessError.ProviderUnavailable(code));
        }
        return provider;
    }
}
