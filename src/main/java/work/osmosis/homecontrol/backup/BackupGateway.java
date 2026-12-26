package work.osmosis.homecontrol.backup;

/** The way to the Pi's own Wi-Fi: the real one goes through the Pi's message hub, the demo one pretends. */
public interface BackupGateway {

    /** The Wi-Fi as last heard, or null if the Pi has never reported one. */
    BackupWifi.State backupWifi();

    /** Asks the Pi to switch it on for a try, or to end one. */
    void tryBackupWifi(boolean on);
}
