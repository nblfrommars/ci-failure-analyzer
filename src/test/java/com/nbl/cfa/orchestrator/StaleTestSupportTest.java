package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class StaleTestSupportTest {
    private final StaleTestSupport support = new StaleTestSupport(null, null, null, "");
    private final String old = "getByRole('button', { name: 'Old name', exact: true })";

    @Test
    void changesOnlyTheLiteralSelectorValue() {
        String original = "await expect(page." + old + ").toBeVisible();";
        String repair = old.replace("Old name", "New name");
        assertEquals(List.of(old), support.selectors(original));
        assertEquals(original.replace(old, repair), support.apply(original, old, repair));
        assertThrows(IllegalArgumentException.class,
                () -> support.apply(original, old, repair.replace("true", "false")));
        assertThrows(IllegalArgumentException.class,
                () -> support.apply(original, old, repair.replace("button", "link")));
        assertThrows(IllegalArgumentException.class,
                () -> support.apply(original, old, repair + ".first()"));
        assertThrows(IllegalArgumentException.class,
                () -> support.apply(original + original, old, repair));
    }
}
