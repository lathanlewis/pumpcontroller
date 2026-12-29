package com.lewis;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.Notification;
import com.lewis.inputs.HvInputCard;
import com.lewis.pumpcontroller.PumpController;
import com.lewis.troughcontroller.TroughController;
import com.pi4j.Pi4J;
import com.pi4j.context.Context;
import com.pi4j.io.gpio.digital.DigitalInput;
import com.pi4j.io.gpio.digital.DigitalOutput;
import com.pi4j.io.gpio.digital.DigitalState;
import com.pi4j.io.gpio.digital.PullResistance;

/**
 * 
 *
 */
public class WaterApp 
{
    private static final Logger logger = LogManager.getLogger(WaterApp.class);

    private static final String FIREBASE_TOPIC = "pump-controller-updates";

    // socketTimeout (seconds) keeps a stuck query from blocking forever
    private static final String PG_URL = "jdbc:postgresql://localhost:5432/pumpdb?connectTimeout=10&socketTimeout=30";
    private static final String PG_USER = "postgres";
    private static       String PG_PWD  = null;

    // Sequent 8 HV Digital Input HAT (SM-I-011)
    private static final int INPUT_CARD_I2C_BUS    = 1;   // /dev/i2c-1
    private static final int INPUT_CARD_STACK_LEVEL = 0;  // jumper setting on the card (0 = I2C address 0x27)
    private static final long INPUT_CARD_DEBOUNCE_MS = 5000; // a new input state must persist this long before we act on it

    // Pump monitoring and control
    // Pin positions relative to board with pin bank on top right corner
    private static final int PIN_PUMP_POWER_SUPPLY  = 27; // GPIO Pin 27 (Physical Pin 13, Col 1, 7 down)
    private static final int PIN_PUMP_RUN_STATE     = 22; // GPIO Pin 22 (Physical Pin 15, Col 1, 8 down))

    // Water trough monitoring and control
    private static final String TROUGH_1_NAME = "upper";
    // true = this trough's float only trips at the low water level and resets as soon as filling starts,
    // so the fill valve is run for TIMED_FILL_MINS (from the config table) instead of until the float resets.
    // false = the float stays active until the trough is full (original behavior).
    private static final boolean TROUGH_1_TIMED_FILL = true;
    // Trough float switch signals (24V AC) come in on the Sequent 8 HV Digital Input HAT (I2C).
    // Channel numbers match the labels printed on the card (1-8).
    private static final int TROUGH1_INPUT_CHANNEL = 1;
    private static final int PIN_TROUGH1_VALVE      = 25; // GPIO Pin 25 (Physical Pin 22, Col 2, 11 down)

    private static final String TROUGH_2_NAME = "lower";
    private static final boolean TROUGH_2_TIMED_FILL = false; // this float switch reports empty and full
    private static final int TROUGH2_INPUT_CHANNEL = 2;
    private static final int PIN_TROUGH2_VALVE      = 16; // GPIO Pin 16 (Physical Pin 36, col 2, 3rd from bottom)


    // Config read from DB
    private int maxRunTimeMins;
    private int max2HourRunTimeMins;
    private int maxFillTimeMins;
    private int minBetweenFillsMins;
    private int timedFillMins;

    private Connection conn = null;

    private DigitalOutput pumpPowerSupply = null;
    private DigitalInput pumpRunState = null;
    private HvInputCard inputCard = null;
    private DigitalOutput trough1Valve = null;
    private DigitalOutput trough2Valve = null;


    // We employ a simple algorithm for detecting leaks. Each second the pump is running, we
    // increment our counter. Each second the pump is off, we decrement the counter down to a
    // floor of 0. If the counter exceeds our configured threshold it means
    private int pumpRuntimeTracker;

    private ScheduledExecutorService scheduler =  null;
    private ScheduledFuture maxRunTimeTask = null;

    static {
        PG_PWD = System.getenv("PG_PWD");
    }

    public WaterApp() {
        // initialize logging level for pi4j
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "INFO");

        scheduler = Executors.newScheduledThreadPool(2);


        // init conn to local postgres DB
        try  {
           conn = DriverManager.getConnection(PG_URL, PG_USER, PG_PWD);
        } catch (SQLException e) {
           logger.error("Database connection error: " + e.getMessage());
        }

        readConfig();

        Context pi4j = Pi4J.newAutoContext();

        // Create our Pump inputs and outputs
        pumpPowerSupply = pi4j.create(DigitalOutput.newConfigBuilder(pi4j)
                .id("pumpPowerSupply")
                .address(PIN_PUMP_POWER_SUPPLY) 
                .provider("gpiod-digital-output")
                .initial(DigitalState.HIGH) // High means the relay is off
                .build());

        pumpRunState = pi4j.create(DigitalInput.newConfigBuilder(pi4j)
                .id("pumpRunState")
                .address(PIN_PUMP_RUN_STATE) 
                .pull(PullResistance.PULL_DOWN) // Use internal pull-down resistor
                .debounce(Long.valueOf(500000)) // 500ms
                .provider("gpiod-digital-input")
                .build());

        // Create our Water Trough inputs (HV input card over I2C) and outputs (valve relays on GPIO)
        inputCard = new HvInputCard(pi4j, INPUT_CARD_I2C_BUS, INPUT_CARD_STACK_LEVEL, INPUT_CARD_DEBOUNCE_MS);

        trough1Valve = pi4j.create(DigitalOutput.newConfigBuilder(pi4j)
                .id("trough1Valve")
                .address(PIN_TROUGH1_VALVE) 
                .provider("gpiod-digital-output")
                .initial(DigitalState.HIGH) // High means the relay is off
                .build());

        trough2Valve = pi4j.create(DigitalOutput.newConfigBuilder(pi4j)
                .id("trough2Valve")
                .address(PIN_TROUGH2_VALVE) 
                .provider("gpiod-digital-output")
                .initial(DigitalState.HIGH) // High means the relay is off
                .build());

        //Init firebase messaging to send messages to android app
        try (InputStream serviceAccount = getClass().getResourceAsStream("/pumpcontroller-android-firebase-adminsdk-fbsvc-a1d24b7736.json")) {
            if (serviceAccount == null) {
                throw new IllegalArgumentException("Resource file not found!");
            }
            
            FirebaseOptions options = new FirebaseOptions.Builder()
            .setCredentials(GoogleCredentials.fromStream(serviceAccount))
            .setConnectTimeout(10000)
            .setReadTimeout(15000)
            .build();

            FirebaseApp.initializeApp(options);
        } catch (IOException e) {
            e.printStackTrace();
        }


        new PumpController(conn, maxRunTimeMins, max2HourRunTimeMins, pumpRunState, pumpPowerSupply);
        // A timed fill value of 0 means the float controls the valve. If a trough is set to timed fill but the
        // config value is missing, it would silently fall back to float mode, so flag it loudly.
        if ((TROUGH_1_TIMED_FILL || TROUGH_2_TIMED_FILL) && timedFillMins <= 0) {
            logger.error("A trough is set to timed fill but TIMED_FILL_MINS is missing or not positive in the config table.");
        }
        int trough1TimedFillMins = TROUGH_1_TIMED_FILL ? timedFillMins : 0;
        int trough2TimedFillMins = TROUGH_2_TIMED_FILL ? timedFillMins : 0;

        new TroughController(TROUGH_1_NAME, maxFillTimeMins, minBetweenFillsMins, trough1TimedFillMins, conn, inputCard, TROUGH1_INPUT_CHANNEL, trough1Valve);
        new TroughController(TROUGH_2_NAME, maxFillTimeMins, minBetweenFillsMins, trough2TimedFillMins, conn, inputCard, TROUGH2_INPUT_CHANNEL, trough2Valve);
        

         // Keep us running indefinitely
        try {
            while (true) {
                Thread.sleep(1000);
            }
        } catch (InterruptedException e) {}

        scheduler.shutdown();
        inputCard.close();
        pi4j.shutdown();
    }

    public static void sendPushNotification(String name, String state) {
        try {
            Message message = Message.builder()
                    .setTopic(FIREBASE_TOPIC)
                    .putData("title", name)      
                    .putData("body", state)       
                    .setAndroidConfig(AndroidConfig.builder()
                            .setPriority(AndroidConfig.Priority.HIGH)
                            .build())
                    .build();

            long start = System.nanoTime();
            FirebaseMessaging.getInstance().send(message);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (ms > 2000) {
                logger.warn("Push notification '" + name + "' took " + ms + " ms");
            }

        // // Step 1: Build the notification visual content
        // Notification notification = Notification.builder()
        //         .setTitle(name)
        //         .setBody(state)
        //         .build();

        // // Step 2: Build the core message payload
        // Message message = Message.builder()
        //         .setTopic(FIREBASE_TOPIC)
        //         .setNotification(notification)
        //         // .putData("click_action", "FLUTTER_NOTIFICATION_CLICK") // Optional custom data
        //         // .putData("customKey", "customValue")                     // Optional custom data
        //         //.setToken("cSxj3qcSTpu1XrBHNTQj29:APA91bG6a9vi6ivURJpCsiFumJrYlcRfsz-EIaXGauddH8QCQI5uPj-bCTwhNeICDRrHP_kOdFJBbF9w9YIdaSFCH50kLiEp7efq-BCx6yLvWFHA0Uuo35Y") // Target device registration token
        //         .build();

            // Step 3: Send the message via Firebase Messaging
            // String response = FirebaseMessaging.getInstance().send(message);
            // System.out.println("Successfully sent message: " + response);
        } catch (FirebaseMessagingException e) {
            logger.error("Error sending FCM message '" + name + " " + state + "': " + e.getMessage());
        } catch (Exception e) {
            logger.error("Unexpected error sending push notification '" + name + " " + state + "': " + e.getMessage(), e);
        }
    }


    private void readConfig() {
        String sqlQuery = "SELECT value FROM config WHERE param = ?";

        try {
            PreparedStatement pstmt = conn.prepareStatement(sqlQuery);

        
            pstmt.setString(1, "MAX_RUN_TIME_MINS");
            ResultSet rs = pstmt.executeQuery();

            if (rs.next()) {
                maxRunTimeMins = Integer.parseInt(rs.getString("value")); 

                logger.warn("MAX_RUN_TIME_MINS: " + maxRunTimeMins);
            } else {
                logger.warn("No MAX_RUN_TIME_MINS");
            }

            pstmt.setString(1, "MAX_2_HOUR_RUN_TIME_MINS");
            rs = pstmt.executeQuery();

            if (rs.next()) {
                max2HourRunTimeMins = Integer.parseInt(rs.getString("value")); 

                logger.warn("MAX_2_HOUR_RUN_TIME_MINS: " + max2HourRunTimeMins);
            } else {
                logger.warn("No MAX_2_HOUR_RUN_TIME_MINS");
            }

            pstmt.setString(1, "MAX_FILL_TIME_MINS");
            rs = pstmt.executeQuery();

            if (rs.next()) {
                maxFillTimeMins = Integer.parseInt(rs.getString("value")); 

                logger.warn("MAX_FILL_TIME_MINS: " + maxFillTimeMins);
            } else {
                logger.warn("No MAX_FILL_TIME_MINS");
            }

            pstmt.setString(1, "MIN_BETWEEN_FILLS_MINS");
            rs = pstmt.executeQuery();

            if (rs.next()) {
                minBetweenFillsMins = Integer.parseInt(rs.getString("value")); 

                logger.warn("MIN_BETWEEN_FILLS_MINS: " + minBetweenFillsMins);
            } else {
                logger.warn("No MIN_BETWEEN_FILLS_MINS");
            }

            pstmt.setString(1, "TIMED_FILL_MINS");
            rs = pstmt.executeQuery();

            if (rs.next()) {
                timedFillMins = Integer.parseInt(rs.getString("value")); 

                logger.warn("TIMED_FILL_MINS: " + timedFillMins);
            } else {
                logger.warn("No TIMED_FILL_MINS");
            }

        } catch (SQLException e) {
            e.printStackTrace();
        }

    }

    public int getMaxRunTimeMins() {
        return maxRunTimeMins;
    }

    public int getTimedFillMins() {
        return timedFillMins;
    }

    public int getMax2HourRunTimeMins() {
        return max2HourRunTimeMins;
    }


    public static void main( String[] args )
    {
        new WaterApp();
    }
}