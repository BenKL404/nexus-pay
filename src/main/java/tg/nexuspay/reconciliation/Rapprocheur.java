package tg.nexuspay.reconciliation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import tg.nexuspay.payment.Payment;

/**
 * La comparaison elle-même, sans base ni réseau : testable directement ({@code RapprocheurTest}).
 * <p>
 * <b>Passage de minuit</b> : un paiement créé à 23 h 59 peut figurer au relevé du lendemain. Nos paiements du jour J
 * sont donc cherchés dans les relevés de J <em>et</em> de J+1 avant d'être déclarés absents chez l'opérateur. Les
 * lignes du relevé de J, elles, sont cherchées parmi <em>tous</em> nos paiements, quelle que soit leur date
 * ({@code paiementParReference}) : un paiement créé la veille au soir n'est pas un écart.
 */
public final class Rapprocheur {

    private Rapprocheur() {
    }

    /**
     * @param nosPaiements         nos paiements transmis à cet opérateur et créés le jour J
     * @param releveDuJour         relevé de l'opérateur pour J
     * @param releveDuLendemain    relevé pour J+1, seulement pour ne pas déclarer absent un paiement de fin de journée
     * @param paiementParReference recherche d'un de nos paiements par référence opérateur, toutes dates confondues
     */
    public static List<Ecart> comparer(List<Payment> nosPaiements, List<LigneReleve> releveDuJour,
                                       List<LigneReleve> releveDuLendemain,
                                       Function<String, Optional<Payment>> paiementParReference) {
        List<Ecart> ecarts = new ArrayList<>();

        Map<String, List<LigneReleve>> lignesParReference = new LinkedHashMap<>();
        for (LigneReleve l : releveDuJour) {
            lignesParReference.computeIfAbsent(l.providerReference(), r -> new ArrayList<>()).add(l);
        }
        for (Map.Entry<String, List<LigneReleve>> e : lignesParReference.entrySet()) {
            String reference = e.getKey();
            LigneReleve ligne = e.getValue().getFirst();
            Optional<Payment> trouve = paiementParReference.apply(reference);
            if (e.getValue().size() > 1) {
                ecarts.add(new Ecart(Ecart.Type.DOUBLON_RELEVE, reference, trouve.map(Payment::getId).orElse(null),
                        null, ligne.status(), null, ligne.amount()));
            }
            if (trouve.isEmpty()) {
                ecarts.add(new Ecart(Ecart.Type.ABSENT_CHEZ_NOUS, reference, null, null, ligne.status(), null, ligne.amount()));
                continue;
            }
            Payment p = trouve.get();
            if (p.getStatus() != ligne.status()) {
                ecarts.add(new Ecart(Ecart.Type.STATUT_DIFFERENT, reference, p.getId(), p.getStatus(), ligne.status(),
                        null, null));
            }
            if (p.getAmount() != ligne.amount()) {
                ecarts.add(new Ecart(Ecart.Type.MONTANT_DIFFERENT, reference, p.getId(), null, null, p.getAmount(),
                        ligne.amount()));
            }
        }

        Set<String> connues = new HashSet<>(lignesParReference.keySet());
        releveDuLendemain.forEach(l -> connues.add(l.providerReference()));
        for (Payment p : nosPaiements) {
            if (!connues.contains(p.getProviderReference())) {
                ecarts.add(new Ecart(Ecart.Type.ABSENT_CHEZ_OPERATEUR, p.getProviderReference(), p.getId(),
                        p.getStatus(), null, p.getAmount(), null));
            }
        }
        return ecarts;
    }
}
