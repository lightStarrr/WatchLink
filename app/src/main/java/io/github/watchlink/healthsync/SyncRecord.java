package io.github.watchlink.healthsync;

import java.time.ZoneId;

/** Numeric, normalized data only. Identifiers are scoped hashes, never account names or MACs. */
public record SyncRecord(int kind, long start, long end, long value, long distance,
                         long calories, int mode, String zone) {
    public static final int ACTIVITY = 1, HEART = 2, OXYGEN = 3, STRESS = 4, SLEEP = 5, BREATH = 6, SLEEP_WINDOW = 7, HRV = 8, WRIST = 11, ACTIVITY_MINUTE = 12, SLEEP_HEART = 13, SLEEP_OXYGEN = 14, SLEEP_HRV = 15, WRIST_NIGHT = 17, BODY_TEMPERATURE = 18, OSA = 19;
    public SyncRecord {
        if (kind < ACTIVITY || (kind > HRV && kind != WRIST && kind != ACTIVITY_MINUTE && kind != SLEEP_HEART && kind != SLEEP_OXYGEN && kind != SLEEP_HRV && kind != WRIST_NIGHT && kind != BODY_TEMPERATURE && kind != OSA) || start <= 0 || end <= start
                || end - start > 2L * 86400000 || zone == null || zone.length() > 80)
            throw new IllegalArgumentException("INVALID_RECORD");
        ZoneId.of(zone);
        boolean valid = switch (kind) {
            case SLEEP_HEART, SLEEP_OXYGEN, SLEEP_HRV -> value>0&&value<=(kind==SLEEP_HEART?250:kind==SLEEP_OXYGEN?100:200)
                    &&(mode==0||mode==1)&&((distance==0&&calories==0)||(distance>0&&distance<=value&&calories>=value&&calories<=(kind==SLEEP_HEART?250:kind==SLEEP_OXYGEN?100:200)));
            case ACTIVITY_MINUTE -> value>=0&&value<=1000&&distance>=0&&distance<=10000&&calories>=0&&calories<=100000
                    &&(mode==0||mode==1)&&start%60000==0&&end-start==60000;
            case ACTIVITY -> value >= 0 && value <= 200000 && distance >= 0 && distance <= 1000000
                    && calories >= 0 && calories <= 100000000;
            case HEART -> value > 0 && value <= 250 && (mode == 0 || mode == 1 || mode == 3 || mode == 4 || mode == 5 || mode == 6);
            case OXYGEN -> value > 0 && value <= 100 && (mode == 10 || mode == 3);
            case STRESS -> value > 0 && value <= 100 && (mode == 0 || mode == 1);
            case SLEEP -> value >= 2 && value <= 6;
            case BREATH -> value >= 60 && value <= 500;
            case WRIST_NIGHT -> value>=2000&&value<=4200&&distance>=2000&&distance<=4200&&calories==0&&mode==0;
            case WRIST -> value>=2000&&value<=4200&&mode==0;
            case BODY_TEMPERATURE -> value>0&&value<10000&&distance==0&&calories==0&&mode==0;
            case OSA -> value>=0&&value<=3&&distance==0&&calories==0&&mode==0;
            case HRV -> value > 0 && value <= 200 && mode == 0;
            case SLEEP_WINDOW -> value == 0 && end-start <= 86400000;
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("INVALID_METRIC");
    }
    @Override public String toString() { return "SyncRecord(kind=" + kind + ")"; }
}
