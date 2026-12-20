package io.github.watchlink.xposed;
import android.app.Activity;
import android.os.Bundle;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
final class NativeNotificationApps {
    static final class Item {
        final String id,name;volatile boolean checked;
        Item(String id,String name,boolean checked){this.id=id;this.name=name;this.checked=checked;}
    }
    private static String summary(List<Item> items){
        int count=0;for(Item item:items)if(item.checked)count++;
        return "已读取 "+items.size()+" 个应用，其中 "+count+" 个已开启";
    }
    static void entry(Activity host,OHealthSettingsPage page,Executor worker,BooleanSupplier active,Runnable open){
        var row=page.action("应用通知管理","正在读取…",open);row.setEnabled(false);
        load(host,page,worker,active,row,false);
    }
    static void render(Activity host,OHealthSettingsPage page,Executor worker,BooleanSupplier active){
        page.section("应用通知管理");
        load(host,page,worker,active,page.action("应用通知当前状态","正在读取…",null),true);
    }
    static void load(Activity host,OHealthSettingsPage page,Executor worker,BooleanSupplier active,OHealthSettingsPage.Row status,boolean details){
        worker.execute(()->{
            List<Item> items=new ArrayList<>();int count=0;
            try{
                Bundle data=NotificationPrefsWire.request(host.getApplicationContext(),"apps","",false,false);
                if(!data.getBoolean("ok"))throw new IllegalStateException();
                var ids=data.getStringArrayList("ids");var states=data.getBooleanArray("states");var pm=host.getPackageManager();
                for(int i=0;i<states.length;i++){
                    String id=ids.get(i),name=id;
                    if(details)try{name=pm.getApplicationLabel(pm.getApplicationInfo(id,0)).toString();}catch(Exception ignored){}
                    items.add(new Item(id,name,states[i]));if(states[i])count++;
                }
                items.sort(Comparator.comparing((Item item)->item.checked).reversed().thenComparing(item->item.name));
            }catch(Exception | LinkageError e){host.runOnUiThread(()->{if(active.getAsBoolean()){status.setEnabled(true);status.setText("未获授权或暂无可读取的应用设置");}});return;}
            String text=summary(items);
            host.runOnUiThread(()->{
                if(!active.getAsBoolean())return;
                status.setText(text);status.setEnabled(true);
                if(!details)return;
                try{
                    var rows=page.appRows;
                    ClassLoader cl=host.getClassLoader();Class<?> edit=cl.loadClass("androidx.preference.EditTextPreference");
                    Object search=edit.getConstructor(android.content.Context.class).newInstance(host);
                    Class<?> listener=cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
                    Object callback=java.lang.reflect.Proxy.newProxyInstance(cl,new Class[]{listener},(proxy,m,args)->{
                        if(m.getName().equals("hashCode"))return System.identityHashCode(proxy);
                        if(m.getName().equals("equals"))return proxy==args[0];
                        if(!m.getName().equals("onPreferenceChange"))return "AppSearch";
                        String q=String.valueOf(args[1]).trim().toLowerCase(Locale.ROOT);
                        for(int i=0;i<rows.size();i++){
                            Item item=items.get(i);Object pref=rows.get(i).pref;
                            pref.getClass().getMethod("setVisible",boolean.class).invoke(pref,(item.name+" "+item.id).toLowerCase(Locale.ROOT).contains(q));
                        }
                        edit.getMethod("setSummary",CharSequence.class).invoke(search,q.isEmpty()?"按名称或包名搜索":q);return true;
                    });
                    edit.getMethod("setPersistent",boolean.class).invoke(search,false);
                    edit.getMethod("setKey",String.class).invoke(search,"watchlink_search_apps");
                    edit.getMethod("setTitle",CharSequence.class).invoke(search,"搜索应用");
                    edit.getMethod("setOnPreferenceChangeListener",listener).invoke(search,callback);
                    page.addSearch(search);
                }catch(Exception ignored){}
                for(Item item:items){
                    final boolean initial=item.checked;
                    var row=page.toggle(item.name,initial?"已开启":"已关闭",initial,(button,next)->{
                        if(!active.getAsBoolean()){button.setChecked(item.checked);return;}
                        boolean prior=item.checked;
                        if(prior==next)return;
                        button.setEnabled(false);button.setText("正在保存…");
                        worker.execute(()->{
                            Bundle data;
                            try{data=NotificationPrefsWire.request(host.getApplicationContext(),"appSet",item.id,prior,next);}
                            catch(Exception|LinkageError e){data=null;}
                            final Bundle result=data;
                            host.runOnUiThread(()->{
                                if(!active.getAsBoolean())return;
                                boolean ok=result!=null&&result.getBoolean("ok")&&result.containsKey("enabled")&&result.getBoolean("enabled")==next;
                                if(ok){
                                    item.checked=next;button.setChecked(next);button.setText(next?"已开启":"已关闭");
                                    status.setText(summary(items));
                                }else{
                                    button.setChecked(prior);button.setText(prior?"已开启":"已关闭");
                                    android.widget.Toast.makeText(host,NotificationPrefsWire.errorText(result),android.widget.Toast.LENGTH_SHORT).show();
                                }
                                button.setEnabled(true);
                            });
                        });
                    });
                    page.appRows.add(row);
                }
            });
        });
    }
}
