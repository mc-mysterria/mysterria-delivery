package net.mysterria.delivery;

import net.mysterria.delivery.domain.delivery.model.QueuedDelivery;
import net.mysterria.delivery.domain.delivery.service.DeliveryLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeliveryLedgerTest {

    private static final Logger LOGGER = Logger.getLogger("test");
    private static final UUID PLAYER = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");

    @Test
    void migratesTheLegacyQueueWithoutTurningNumbersIntoDecimals(@TempDir Path folder) throws Exception {
        Files.writeString(folder.resolve("queue.json"), """
                [{"purchaseId":"p-1","playerUuid":"%s","playerName":"steve",
                  "purchaseRequest":{"purchaseId":"p-1","metadata":{"commands":["emporium give {player} {reward}"],"reward":100}},
                  "queuedAt":"2026-01-01T10:00:00","retryCount":0}]
                """.formatted(PLAYER));

        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);

        assertTrue(ledger.isQueued("p-1"));
        assertTrue(Files.exists(folder.resolve("ledger.json")));
        assertFalse(Files.exists(folder.resolve("queue.json")));
        List<QueuedDelivery> taken = ledger.queuedFor(PLAYER);
        assertEquals("100", taken.getFirst().getPurchaseRequest().metadataValue("reward"));
    }

    @Test
    void deliveredPurchasesSurviveARestartAndQueuedOnesAreTakenOnce(@TempDir Path folder) {
        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);
        ledger.markDelivered("p-2");
        ledger.queue(QueuedDelivery.builder().purchaseId("p-3").playerUuid(PLAYER).build()).join();

        DeliveryLedger restarted = new DeliveryLedger(folder.toFile(), LOGGER);
        assertTrue(restarted.isDelivered("p-2"));
        assertEquals(1, restarted.queuedFor(PLAYER).size());
        restarted.start(restarted.queuedFor(PLAYER).getFirst());
        restarted.markDelivered("p-3").join();
        assertEquals(0, restarted.queuedFor(PLAYER).size());
        DeliveryLedger again = new DeliveryLedger(folder.toFile(), LOGGER);
        assertFalse(again.isQueued("p-3") || again.isFailed("p-3"));
        assertTrue(again.isDelivered("p-3") && again.isDelivered("p-2"));
    }

    @Test
    void whatThePlayerAlreadyGotIsRememberedUntilTheRestArrives(@TempDir Path folder) {
        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);
        QueuedDelivery rest = QueuedDelivery.builder().purchaseId("p-4").playerUuid(PLAYER).done(List.of("mwskin unlock {player} A b")).build();
        ledger.queue(rest);
        ledger.markFailed(rest, "no").join();

        DeliveryLedger restarted = new DeliveryLedger(folder.toFile(), LOGGER);
        assertTrue(restarted.isFailed("p-4"));
        assertFalse(restarted.isQueued("p-4"));
        assertEquals(List.of("mwskin unlock {player} A b"), restarted.done("p-4"));

        restarted.queue(rest);
        assertFalse(restarted.isFailed("p-4"));
        restarted.markDelivered("p-4");
        assertFalse(restarted.isQueued("p-4"));
        assertEquals(List.of(), restarted.done("p-4"));
    }

    @Test
    void aCrashWhileDeliveringNeitherRepeatsNorForgetsThePurchase(@TempDir Path folder) {
        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);
        ledger.queue(QueuedDelivery.builder().purchaseId("p-5").playerUuid(PLAYER).done(List.of("a")).build());
        QueuedDelivery taken = ledger.queuedFor(PLAYER).getFirst();
        ledger.start(taken).join();
        assertTrue(ledger.isQueued("p-5"), "a second request in between is answered 'queued'");

        DeliveryLedger crashed = new DeliveryLedger(folder.toFile(), LOGGER);
        assertFalse(crashed.isQueued("p-5"));
        assertTrue(crashed.failed().getFirst().getFailureReason().startsWith("The server stopped"));
        assertEquals(List.of("a"), crashed.done("p-5"));

        ledger.queue(taken);
        ledger.close();
        DeliveryLedger stopped = new DeliveryLedger(folder.toFile(), LOGGER);
        assertTrue(stopped.isQueued("p-5"), "a clean stop puts it back on the queue");
        assertFalse(stopped.isFailed("p-5"));
    }

    @Test
    void aFirstDeliveryIsOnDiskBeforeItRunsAndForgottenWhenItGaveNothing(@TempDir Path folder) {
        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);
        QueuedDelivery first = QueuedDelivery.builder().purchaseId("p-8").playerUuid(PLAYER).build();
        ledger.start(first).join();
        assertTrue(ledger.isQueued("p-8"));
        assertFalse(ledger.isInterrupted("p-8"));
        assertTrue(new DeliveryLedger(folder.toFile(), LOGGER).isInterrupted("p-8"));

        ledger.cancel("p-8").join();
        assertFalse(ledger.isQueued("p-8"));
        assertFalse(new DeliveryLedger(folder.toFile(), LOGGER).isFailed("p-8"));

        ledger.markFailed(first, "no").join();
        ledger.start(first).join();
        ledger.cancel("p-8").join();
        DeliveryLedger restarted = new DeliveryLedger(folder.toFile(), LOGGER);
        assertTrue(restarted.isFailed("p-8"));
        assertFalse(restarted.isInterrupted("p-8") || restarted.isQueued("p-8"));
    }

    @Test
    void aFailedWriteIsReportedAndGoesWithTheNextOne(@TempDir Path folder) throws Exception {
        DeliveryLedger ledger = new DeliveryLedger(folder.toFile(), LOGGER);
        Path inTheWay = Files.createDirectory(folder.resolve("ledger.json.tmp"));
        assertThrows(CompletionException.class, () -> ledger.markDelivered("p-6").join());

        Files.delete(inTheWay);
        ledger.markDelivered("p-7").join();
        DeliveryLedger restarted = new DeliveryLedger(folder.toFile(), LOGGER);
        assertTrue(restarted.isDelivered("p-6") && restarted.isDelivered("p-7"));
    }
}
