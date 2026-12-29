package com.lewis.troughcontroller;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.lewis.WaterApp;
import com.lewis.inputs.HvInputCard;
import com.pi4j.io.gpio.digital.DigitalOutput;

/**
 * Controls the fill valve for one water trough. The float switch signal (24V AC when the trough is
 * empty) is read through one channel of the Sequent HV input card.
 *
 * Two modes are supported:
 *
 * 1) Float mode (timedFillMins == 0): the valve opens when the float reports empty and closes when the
 *    float reports full. A max fill time acts as a safety net.
 *
 * 2) Timed mode (timedFillMins > 0): for a float switch that trips when the water drops to a set level
 *    but resets almost as soon as filling begins, so it can't tell us when the trough is full. The valve
 *    opens when the float reports empty and a timer closes it again after timedFillMins. The float
 *    resetting during the fill is expected and is ignored.
 */
public class TroughController 
{
    private static final Logger logger = LogManager.getLogger(TroughController.class);

    private Connection conn = null;
    private HvInputCard inputCard = null;
    private int inputChannel = 0;
    private DigitalOutput troughValve = null;
    private LocalDateTime lastValveOpenTS = null;
    private String name = null;
    private int maxFillTimeMins = 0;
    private int minBetweenFillsMins = 0;
    private int timedFillMins = 0;
    private boolean timedMode = false;
    private volatile boolean valveLockout = false;

    // Timed mode only: true from the moment the valve opens until the timed fill completes
    private boolean timedFillActive = false;

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private ScheduledFuture maxFillTimeTimer = null;
    private ScheduledFuture delayFillTimer = null;
    private ScheduledFuture timedFillTimer = null;

    /**
     * @param timedFillMins  0 to use the float to close the valve (original behavior), or the number of
     *                       minutes to run the valve for each fill (timed mode)
     */
    public TroughController(String name, int maxFillTimeMins, int minBetweenFillsMins, int timedFillMins, Connection conn,
                            HvInputCard inputCard, int inputChannel, DigitalOutput troughValve) {
        this.name = name;
        this.maxFillTimeMins = maxFillTimeMins;
        this.minBetweenFillsMins = minBetweenFillsMins;
        this.timedFillMins = timedFillMins;
        this.timedMode = timedFillMins > 0;
        this.conn = conn;
        this.inputCard = inputCard;
        this.inputChannel = inputChannel;
        this.troughValve = troughValve;

        if (timedMode) {
            logger.info("Trough " + name + " is using timed fill: " + timedFillMins + " minutes per fill.");
            if (maxFillTimeMins > 0 && timedFillMins > maxFillTimeMins) {
                logger.warn("Trough " + name + " timed fill (" + timedFillMins + " mins) is longer than the max fill time ("
                        + maxFillTimeMins + " mins). The timed fill value is used.");
            }
        }

        // Listen for float switch changes. An active input (24V present) means the trough is empty.
        this.inputCard.addListener(inputChannel, active -> {
            if (active) {
                troughEmpty();
            } else {
                troughFull();
            }
        });

        // If the trough is empty, go ahead and fill it up. Otherwise default our valve to off.
        if (this.inputCard.isActive(inputChannel)) {
            troughEmpty();
        } else {
            // high low is reversed on this relay
            logger.info("Trough " + name + " is full on initialization. Defaulting valve to off.");
            troughValve.high();
        }

    }

    protected synchronized void troughEmpty() {
        // Make sure we haven't locked out the valve due to an error condition first.
        if (! valveLockout) {
            // In timed mode a fill is already running. The float shouldn't report empty again during it, but
            // if it flickers we must not restart the timer or trip the "refilled too recently" check.
            if (timedMode && timedFillActive) {
                logger.info("Trough " + name + " reporting empty but a timed fill is already running. Ignoring.");
                return;
            }

            logger.info("Trough " + name + " is empty.");

            // We check to see how long it has been since we last filled the trough. We enforce a delay period so that we don't
            // try to keep refilling it in case there is a problem with the float switch
            LocalDateTime currentTime = LocalDateTime.now();

            long elapsedMinutes = Long.MAX_VALUE;
            if (lastValveOpenTS != null) {
                elapsedMinutes = ChronoUnit.MINUTES.between(lastValveOpenTS, currentTime);
            }

            if (elapsedMinutes >= minBetweenFillsMins) {
                logger.info("Turning on valve for trough: " + name);

                // high low is reversed on this relay
                troughValve.low();

                lastValveOpenTS = LocalDateTime.now();

                // Start the timer that closes the valve before doing anything slow (push notification, database),
                // so a delay there can't stretch the fill.
                if (timedMode) {
                    // Close the valve after the configured fill time. The float is not used to end the fill.
                    timedFillActive = true;
                    timedFillTimer = scheduler.schedule(this::timedFillComplete, timedFillMins, TimeUnit.MINUTES);
                } else {
                    // Set a timer to turn off the valve if we run too long (i.e. float switch damaged)
                    Runnable task = () -> {
                        try {
                            // We've set the max fill time based on worst case filling of the trough plus a buffer. If we've
                            // exceeded it then one of two things is true: 1) the float switch is messed up, or 2) we've disabled
                            // the fill valve via the circuit rocket switch (normal case when trough not being used). We lock
                            // out the fill valve and send an alert so someone can fix it if case 1). In case 2), the state can
                            // unlocked by manually moving the float switch up to full and back down to empty.
                            logger.warn("Trough has been filling for too long. Locking out trough: " + name);
                            valveLockout = true;

                            // high low is reversed on this relay
                            troughValve.high();

                            WaterApp.sendPushNotification("trough " + name, "off");

                            WaterApp.sendPushNotification("error" + name, "Trough " + name + " filling too long. Locked out");
                        } catch (Exception e) {
                            logger.error("Error executing task: " + e.getMessage());
                        }
                    };
                    maxFillTimeTimer = scheduler.schedule(task, maxFillTimeMins, TimeUnit.MINUTES);
                }

                // Tell the android app
                WaterApp.sendPushNotification("trough " + name, "on");

                // Log the event
                logEvent(false);
            } else {
                // Shouldn't need to refill again so soon so notify of the issue and lockout
                logger.warn("Trough " + name + " reporting empty but we just refilled recently. Locking out.");
                valveLockout = true;

                WaterApp.sendPushNotification("error" + name, "Trough " + name + " reporting empty but we just refilled recently. Locking out.");
            }
        }
    }

    protected synchronized void troughFull() {
        if (timedMode) {
            // The float resetting is expected right after the fill starts, and it says nothing about how full the
            // trough is, so the valve is left alone. The timer ends the fill.
            if (valveLockout) {
                // A reset while locked out means someone has dealt with the problem (e.g. lifted the float by hand
                // or the water came back), so put the trough back in service.
                valveLockout = false;
                lastValveOpenTS = null;
                logger.info("Trough " + name + " float reset while locked out. Lockout cleared.");
            } else if (timedFillActive) {
                logger.info("Trough " + name + " float reset (water rising). Timed fill continues.");
            } else {
                logger.info("Trough " + name + " float reset.");
            }
            return;
        }

        // We allow a lockout condition to be cleared by moving the float switch to full. This is useful when putting
        // the trough back in service after disabling via the rocker switch (which causes the max fill timer to pop and 
        // lockout the valve). 
        valveLockout = false;
        lastValveOpenTS =  null; 


        logger.info("Trough " + name + " is full. Turning off valve.");

        // high low is reversed on this relay
        troughValve.high();

        WaterApp.sendPushNotification("trough " + name, "off");


        // Cancel any fill timers we have running
        if (maxFillTimeTimer != null) {
            maxFillTimeTimer.cancel(true);
        }
        if (delayFillTimer != null) {
            delayFillTimer.cancel(true);
        }

        logEvent(true);
    }

    // Timed mode only: runs when the fill timer expires
    protected synchronized void timedFillComplete() {
        try {
            if (!timedFillActive) {
                return;
            }
            timedFillActive = false;

            logger.info("Timed fill complete for trough " + name + " after " + timedFillMins + " minutes. Turning off valve.");

            // high low is reversed on this relay
            troughValve.high();

            WaterApp.sendPushNotification("trough " + name, "off");

            logEvent(true);

            // The float should have reset once the water rose. If it still reports empty, the fill didn't work
            // (no water, valve stuck, fill time too short) so lock out and alert rather than leaving the trough
            // dry with no notice. Moving the float up and back down clears the lockout.
            if (inputCard.isActive(inputChannel)) {
                logger.warn("Trough " + name + " still reporting empty after timed fill. Locking out.");
                valveLockout = true;

                WaterApp.sendPushNotification("error" + name, "Trough " + name + " still reporting empty after timed fill. Locked out");
            }
        } catch (Exception e) {
            logger.error("Error completing timed fill for trough " + name + ": " + e.getMessage(), e);
        }
    }

    private void logEvent(boolean full) {
        try (PreparedStatement insertEvent = conn.prepareStatement("INSERT INTO events(eventSource, eventValue) VALUES(?,?)")) {
            insertEvent.setObject(1, "trough-" + name, java.sql.Types.OTHER);
            insertEvent.setObject(2, full, java.sql.Types.OTHER);

            insertEvent.executeUpdate();
        } catch (SQLException e) {
            logger.error("Database error: " + e.getMessage());
        }
    }

}