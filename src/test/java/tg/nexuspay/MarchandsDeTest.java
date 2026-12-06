package tg.nexuspay;

import java.util.UUID;

/**
 * Les marchands de test, créés par {@code src/test/resources/db/migration/V5_1__marchands_de_test.sql}.
 * Cette migration n'existe que dans les tests : elle n'est pas dans le jar de production.
 */
public final class MarchandsDeTest {

    public static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    public static final String CLE_A = "np_test_marchand_A_cle_de_test_000000000000001";

    public static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    public static final String CLE_B = "np_test_marchand_B_cle_de_test_000000000000002";

    /** Marchand désactivé : sa clé, pourtant correcte, doit être refusée. */
    public static final UUID C_DESACTIVE = UUID.fromString("33333333-3333-3333-3333-333333333333");
    public static final String CLE_C_DESACTIVE = "np_test_marchand_C_cle_de_test_000000000000003";

    private MarchandsDeTest() {
    }

    public static String bearer(String cle) {
        return "Bearer " + cle;
    }
}
