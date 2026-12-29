package com.lewis.inputs;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.lewis.WaterApp;
import com.pi4j.context.Context;
import com.pi4j.io.i2c.I2C;

/**
 * Driver for the Sequent Microsystems "Eight HV Digital Inputs" stackable HAT (SM-I-011).
 *
 * The card is controlled over I2C. Its firmware keeps a register map (see Sequent's 8inputs-rpi
 * source, data.h). Registers 0-3 are a raw I/O-expander compatibility view of the opto pins, which
 * flickers with AC signals and is NOT what we want. Register 4 holds the card's own processed input
 * state (bit N-1 set = channel N on), and register 5 is a separate AC-input register.
 * Cards live at I2C addresses 0x20-0x27, set by the stack-level jumpers (stack level 0 = 0x27,
 * level 7 = 0x20).
 *
 * The card has no interrupt line wired to the Pi, so we poll. Changes are debounced in BOTH directions:
 * a channel only changes state after its raw reading has differed from the reported state continuously
 * for {@code debounceMillis}. Short glitches (float chatter from turbulent water, induced noise) in
 * either direction are ignored, like the 500 ms debounce on the old GPIO inputs.
 *
 * Channels are numbered 1-8 to match the labels printed on the card.
 */
public class HvInputCard implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(HvInputCard.class);

    // Register 4 = processed opto input state, same one the "8inputs" CLI reads for its input read.
    // Register 5 = AC input register (the CLI's "optacrd"). Try 0x05 if 0x04 flickers with your 24V AC.
    // (Registers 0-3 are raw expander pins and should not be used.)
    // Testing with 24V AC showed register 4 flickering between samples while register 5 was steady,
    // so we read register 5. Switch back to 0x04 for DC signals.
    private static final int REG_INPUT_PORT = 0x05;
    private static final int BASE_ADDRESS   = 0x20;
    private static final int NUM_CHANNELS   = 8;

    // How we read the input register:
    //  true  = run "i2cget -y <bus> <addr> 0x00" (needs i2c-tools). This uses an SMBus read with a
    //          repeated start, which is the one method confirmed to return correct data on this card.
    //  false = use Pi4J's I2C readRegister() (needs pi4j-plugin-linuxfs). In testing this returned 0xFF
    //          regardless of input state on this card, so it is off by default.
    private static final boolean USE_I2CGET = true;
    private static final long I2CGET_TIMEOUT_MS = 500;

    // In registers 4 and 5 a SET bit means the input is on (Sequent's CLI treats it that way).
    private static final boolean ACTIVE_LOW = false;

    // Maps card channel (index 0 = channel 1) to a bit in the input register. In Sequent's source,
    // channel N is bit N-1 with no remapping.
    private static final int[] CHANNEL_TO_BIT = { 0, 1, 2, 3, 4, 5, 6, 7 };

    private static final long POLL_INTERVAL_MS = USE_I2CGET ? 100 : 25;
    private static final int  MAX_FAILURES_BEFORE_ALERT = (int) (1000 / POLL_INTERVAL_MS); // ~1 second of failed reads

    private final I2C i2c;      // null when USE_I2CGET
    private final int address;
    private final int i2cBus;
    private final long debounceNanos;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hv-input-card-poller");
        t.setDaemon(true);
        return t;
    });

    // Listener callbacks (which may do slow network and database work) run here, never on the poller
    // thread, so a stuck callback can't stop us from seeing the next input change. Single thread so
    // events for the cards are still delivered in order.
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hv-input-card-events");
        t.setDaemon(true);
        return t;
    });
    private long lastPollNanos = 0;

    @SuppressWarnings("unchecked")
    private final Consumer<Boolean>[] listeners = new Consumer[NUM_CHANNELS];
    // nanoTime when the raw reading first differed from the reported state; 0 = currently agrees
    private final long[] differingSinceNanos = new long[NUM_CHANNELS];

    private volatile int activeMask = 0;
    private int lastRaw = -1;
    private int consecutiveFailures = 0;
    private boolean failureAlerted = false;

    /**
     * @param pi4j        Pi4J context
     * @param i2cBus      I2C bus number (1 on all modern Raspberry Pis)
     * @param stackLevel  0-7, as set by the stack-level jumpers on the card
     * @param debounceMillis  how long a new reading must persist before the reported state changes
     */
    public HvInputCard(Context pi4j, int i2cBus, int stackLevel, long debounceMillis) {
        if (stackLevel < 0 || stackLevel > 7) {
            throw new IllegalArgumentException("stackLevel must be 0-7");
        }
        this.address = BASE_ADDRESS + (0x07 ^ stackLevel);
        this.debounceNanos = TimeUnit.MILLISECONDS.toNanos(debounceMillis);

        this.i2cBus = i2cBus;

        if (USE_I2CGET) {
            this.i2c = null;
        } else {
            this.i2c = pi4j.create(I2C.newConfigBuilder(pi4j)
                    .id("hvInputCard-" + stackLevel)
                    .bus(i2cBus)
                    .device(address)
                    .provider("linuxfs-i2c")
                    .build());
        }

        logger.info(String.format("HV input card at stack level %d, I2C address 0x%02X", stackLevel, address));

        // Prime the state with an immediate read so isActive() is correct right away
        // and we don't fire spurious change events on the first poll.
        // Don't trust a single sample at startup: a noise blip here would make a full trough look
        // empty and open its valve. Sample for one debounce period and take the majority per channel.
        int[] activeCounts = new int[NUM_CHANNELS];
        int samples = 0;
        int lastGoodRaw = -1;
        long deadline = System.nanoTime() + debounceNanos;
        do {
            int raw = readRaw();
            if (raw >= 0) {
                samples++;
                lastGoodRaw = raw;
                for (int ch = 0; ch < NUM_CHANNELS; ch++) {
                    if (decodeActive(raw, ch)) {
                        activeCounts[ch]++;
                    }
                }
            }
            if (System.nanoTime() < deadline) {
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } while (System.nanoTime() < deadline);

        if (samples == 0) {
            throw new IllegalStateException(String.format("Unable to read HV input card at I2C address 0x%02X. "
                    + "Check I2C is enabled and run 'i2cdetect -y %d'.", address, i2cBus));
        }

        for (int ch = 0; ch < NUM_CHANNELS; ch++) {
            boolean active = activeCounts[ch] * 2 > samples;
            if (active) {
                activeMask |= (1 << ch);
            }
            if (activeCounts[ch] > 0) {
                // Only log channels that saw any signal, so unused channels don't clutter the log
                logger.info(String.format("Channel %d startup: %d of %d samples active -> %s",
                        ch + 1, activeCounts[ch], samples, active ? "ACTIVE" : "inactive"));
            }
        }
        lastRaw = lastGoodRaw;
        logger.info(String.format("Initial raw input byte: 0x%02X (%d samples)", lastGoodRaw, samples));

        poller.scheduleWithFixedDelay(this::poll, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** Register a listener for a channel (1-8). Called with true when active, false when inactive. */
    public void addListener(int channel, Consumer<Boolean> listener) {
        listeners[toIndex(channel)] = listener;
    }

    /** Current (debounced) state of a channel (1-8). */
    public boolean isActive(int channel) {
        return (activeMask & (1 << toIndex(channel))) != 0;
    }

    private int toIndex(int channel) {
        if (channel < 1 || channel > NUM_CHANNELS) {
            throw new IllegalArgumentException("channel must be 1-8");
        }
        return channel - 1;
    }

    private boolean decodeActive(int raw, int channelIndex) {
        int bit = (raw >> CHANNEL_TO_BIT[channelIndex]) & 1;
        return ACTIVE_LOW ? bit == 0 : bit == 1;
    }

    private int readRaw() {
        try {
            if (!USE_I2CGET) {
                int raw = i2c.readRegister(REG_INPUT_PORT);
                return raw < 0 ? -1 : (raw & 0xFF);
            }

            Process p = new ProcessBuilder("i2cget", "-y", Integer.toString(i2cBus),
                    String.format("0x%02X", address), String.format("0x%02X", REG_INPUT_PORT))
                    .redirectErrorStream(true)
                    .start();

            if (!p.waitFor(I2CGET_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                logger.debug("i2cget timed out");
                return -1;
            }

            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.exitValue() != 0) {
                logger.debug("i2cget failed: " + out);
                return -1;
            }
            return Integer.decode(out) & 0xFF;   // i2cget prints e.g. "0xf3"
        } catch (Exception e) {
            logger.debug("I2C read error: " + e.getMessage());
            return -1;
        }
    }

    private void poll() {
        try {
            int raw = readRaw();

            if (raw < 0) {
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_FAILURES_BEFORE_ALERT && !failureAlerted) {
                    failureAlerted = true;
                    logger.error("Lost communication with HV input card");
                    WaterApp.sendPushNotification("error input card", "Lost communication with HV input card");
                }
                return; // keep last known state
            }

            if (failureAlerted) {
                logger.info("Communication with HV input card restored");
                WaterApp.sendPushNotification("input card", "Communication restored");
            }
            consecutiveFailures = 0;
            failureAlerted = false;

            long now = System.nanoTime();

            // If polling itself was stalled, say so. Our own gaps should be ~100-150 ms.
            if (lastPollNanos != 0 && now - lastPollNanos > TimeUnit.SECONDS.toNanos(2)) {
                logger.warn(String.format("Input polling was stalled for %d ms",
                        TimeUnit.NANOSECONDS.toMillis(now - lastPollNanos)));
            }
            lastPollNanos = now;

            if (raw != lastRaw) {
                logger.info(String.format("Raw input byte changed 0x%02X -> 0x%02X", lastRaw, raw));
                lastRaw = raw;
            }
            for (int ch = 0; ch < NUM_CHANNELS; ch++) {
                boolean rawActive = decodeActive(raw, ch);
                boolean previous = (activeMask & (1 << ch)) != 0;

                if (rawActive == previous) {
                    // Reading agrees with reported state. If we were timing a change, it was a glitch.
                    if (differingSinceNanos[ch] != 0) {
                        logger.info(String.format("Channel %d: ignored %d ms glitch (raw 0x%02X)",
                                ch + 1, TimeUnit.NANOSECONDS.toMillis(now - differingSinceNanos[ch]), raw));
                        differingSinceNanos[ch] = 0;
                    }
                    continue;
                }

                if (differingSinceNanos[ch] == 0) {
                    differingSinceNanos[ch] = now;
                    continue;
                }

                if (now - differingSinceNanos[ch] < debounceNanos) {
                    continue;
                }

                boolean filtered = rawActive;
                differingSinceNanos[ch] = 0;
                logger.info("Channel " + (ch + 1) + " changed to " + (filtered ? "ACTIVE" : "inactive"));

                if (filtered != previous) {
                    activeMask = filtered ? (activeMask | (1 << ch)) : (activeMask & ~(1 << ch));

                    Consumer<Boolean> listener = listeners[ch];
                    if (listener != null) {
                        final int channel = ch + 1;
                        dispatcher.execute(() -> {
                            long start = System.nanoTime();
                            try {
                                listener.accept(filtered);
                            } catch (Throwable e) {
                                logger.error("Listener error on channel " + channel + ": " + e.getMessage(), e);
                            }
                            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                            if (ms > 2000) {
                                logger.warn("Channel " + channel + " listener took " + ms + " ms");
                            }
                        });
                    }
                }
            }
        } catch (Throwable t) {
            // An uncaught exception would silently cancel the polling task, so never let one escape.
            logger.error("Unexpected error polling HV input card: " + t.getMessage(), t);
        }
    }

    @Override
    public void close() {
        poller.shutdownNow();
        dispatcher.shutdownNow();
    }
}