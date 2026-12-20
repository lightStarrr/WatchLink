package io.github.watchlink.healthsync;
import java.util.function.Predicate;
import static io.github.watchlink.setup.WatchLinkPrefs.*;
/** Pure read-only summaries of effective opt-ins; null readers fail closed. */
public final class DeviceMenuSummary {
 public static String page(String tag){return switch(tag){
 case "MenuSportHealthView"->"HEALTH_SYNC";case "MenuNotificationItem"->"NOTIFICATIONS";
 case "MenuIWatchFluidItem"->"LIVE";case "MenuClockView","MenuCalendarView"->"REMINDERS";
 case "MenuSleepItem"->"SLEEP";default->null;};}
 public static String title(String tag){return switch(tag){
 case "MenuSportHealthView"->"健康数据同步";case "MenuNotificationItem"->"通知协同";
 case "MenuIWatchFluidItem"->"流体云与实况窗";case "MenuClockView"->"闹钟与倒计时";
 case "MenuCalendarView"->"日程与待办";case "MenuSleepItem"->"入睡手机联动";
 case "MenuAboutItem"->"关于手表与同步";case "MenuMoreView"->"更多手表设置";default->"";};}
 public static String summary(String tag,Predicate<String> read){
  Predicate<String> p=k->{try{return read!=null&&read.test(k);}catch(RuntimeException e){return false;}};
  if ("MenuSportHealthView".equals(tag)) {
   if (!p.test(HealthSyncConfig.ENABLED)) return "未开启";
   return p.test(HealthSyncConfig.CLOUD) ? "全部数据 · 允许云同步" : "全部数据 · 仅本机";
  }
  String[] keys=switch(tag){
   case "MenuNotificationItem"->new String[]{KEY_NOTIFY_MUTE_DND_ENABLED,KEY_NOTIFY_SILENT_PUSH_ENABLED,KEY_NOTIFY_SILENT_FOCUS_ENABLED,KEY_NOTIFY_SILENT_GAME_ENABLED,KEY_NOTIFY_DISCONNECT_STAGE_ENABLED,KEY_NOTIFY_REMOVAL_SYNC_ENABLED,KEY_NOTIFY_BURST_THROTTLE_ENABLED};
   case "MenuIWatchFluidItem"->new String[]{KEY_LIVE_WINDOW_ENABLED,KEY_GAME_FLASHBACK_ENABLED};
   case "MenuClockView"->new String[]{KEY_ENABLED,KEY_TIMER_ENABLED,KEY_CALENDAR_ENABLED};
   case "MenuCalendarView"->new String[]{KEY_CALENDAR_ENABLED};
   case "MenuSleepItem"->new String[]{KEY_SLEEP_AUTO_DND_ENABLED,KEY_WAKE_EXIT_DND_ENABLED,KEY_SLEEP_PAUSE_MEDIA_ENABLED,KEY_SLEEP_STOP_VIDEO_ENABLED};
   default->new String[0];};
  int n=0;for(String key:keys)if(p.test(key))n++;return n==0?"未开启":"已开启 "+n+" 项";
 }
 private DeviceMenuSummary(){}
}
