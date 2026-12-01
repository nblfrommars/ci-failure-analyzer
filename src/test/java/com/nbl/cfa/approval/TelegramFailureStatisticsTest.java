package com.nbl.cfa.approval;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nbl.cfa.analyzer.FailureStatistics;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TelegramFailureStatisticsTest {
    private static final String REPO = "demo/repo";
    private final TelegramClient telegram = mock(TelegramClient.class);
    private final FailureStatistics data = mock(FailureStatistics.class);
    private final TelegramFailureStatistics statistics = new TelegramFailureStatistics(data, telegram, REPO, 42, 99);

    @Test
    void sendsOnlyToConfiguredChatAndReviewer() {
        statistics.handle(new TelegramClient.Update(1, "", 43, 99, "", "/failure_stats 7"));
        statistics.handle(new TelegramClient.Update(2, "", 42, 98, "", "/failure_stats"));
        verifyNoInteractions(telegram, data);
    }

    @Test
    void sendsReportAsPlainMessageWithRunLinkAndAudit() {
        when(data.topCauses(eq(REPO), any(), any())).thenReturn(List.of(
                new FailureStatistics.Cause("deploy", "registry_pull", 2, 12345, 3, 77L)));
        statistics.handle(new TelegramClient.Update(3, "", 42, 99, "", "/failure_stats 14"));
        var sent = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendAlert(eq(42L), sent.capture());
        assertTrue(sent.getValue().contains("registry_pull) · 2 lượt · Audit #77"));
        assertTrue(sent.getValue().contains("https://github.com/demo/repo/actions/runs/12345/attempts/3"));
    }
}
