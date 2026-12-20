package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.Context;
import java.lang.reflect.*;
import java.util.function.BiConsumer;

/** Bind to the host fragment's existing PreferenceScreen. No overlay or replacement toolbar. */
final class OHealthSettingsPage {
    private final Object fragment,screen;
    private Object group;
    private final ClassLoader loader;
    private int index;
    private final Activity host;
    private Class<?> type(String name)throws ClassNotFoundException{return Class.forName(name,false,loader);}
    private static Object invoke(Object o,String name,Class<?> parameter,Object value){
        try{return o.getClass().getMethod(name,parameter).invoke(o,value);}
        catch(ReflectiveOperationException e){throw new IllegalStateException(e);}
    }
    private interface Callback {Object call(Object[] args)throws Exception;}
    private Object proxy(Class<?> iface,Callback body){
        return Proxy.newProxyInstance(loader,new Class<?>[]{iface},(p,m,a)->switch(m.getName()){
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p==a[0];
            case "toString" -> "DeviceSettingListener";
            default -> body.call(a);
        });
    }
    private interface Init {void run(Object row)throws Exception;}
    private Object block(Init init)throws Exception{
        Object unit=type("kotlin.Unit").getField("INSTANCE").get(null);
        return proxy(type("kotlin.jvm.functions.Function1"),args->{init.run(args[0]);return unit;});
    }
    OHealthSettingsPage(Activity host,Object fragment,Object screen){
        this.host=host;this.fragment=fragment;this.screen=screen;loader=host.getClassLoader();
    }
    final java.util.List<Row> appRows=new java.util.ArrayList<>();
    void addSearch(Object search)throws Exception{invoke(group,"addPreference",type("androidx.preference.Preference"),search);}
    void section(String title){
        try{
            fragment.getClass().getMethod("Q4",type("androidx.preference.PreferenceScreen"),boolean.class,type("kotlin.jvm.functions.Function1")).invoke(fragment,screen,true,block(g->{
                group=g;
                invoke(g,"setKey",String.class,"watchlink_group_"+index++);
                if(!title.isEmpty())invoke(g,"setTitle",CharSequence.class,title);
            }));
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    static final class Row {
        final Object pref;
        Row(Object pref){this.pref=pref;}
        void setEnabled(boolean v){invoke(pref,"setEnabled",boolean.class,v);}
        void setChecked(boolean v){invoke(pref,"setChecked",boolean.class,v);}
        void setText(String s){invoke(pref,"setSummary",CharSequence.class,s);}
    }
    Row toggle(String title,String summary,boolean checked,BiConsumer<Row,Boolean> listener){
        try{
            if(group==null)section("");
            Row[] created=new Row[1];
            fragment.getClass().getMethod("d3",type("com.coui.appcompat.preference.COUIPreferenceCategory"),String.class,type("kotlin.jvm.functions.Function1")).invoke(fragment,group,"watchlink_switch_"+index++,block(p->{
                Row row=created[0]=new Row(p);invoke(p,"setTitle",CharSequence.class,title);
                if(!summary.isBlank())row.setText(summary);
                row.setChecked(checked);
                Class<?> change=type("androidx.preference.Preference$OnPreferenceChangeListener");
                invoke(p,"setOnPreferenceChangeListener",change,proxy(change,a->{listener.accept(row,(Boolean)a[1]);return false;}));
            }));
            return java.util.Objects.requireNonNull(created[0]);
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    Row action(String title,String summary,Runnable click){
        try{
            if(group==null)section("");
            Context c=(Context)screen.getClass().getMethod("getContext").invoke(screen);
            Object p=type("com.coui.appcompat.preference."+(click==null?"COUIPreference":"COUIJumpPreference")).getConstructor(Context.class).newInstance(c);
            invoke(p,"setPersistent",boolean.class,false);invoke(p,"setKey",String.class,"watchlink_row_"+index++);
            invoke(p,"setTitle",CharSequence.class,title);Row row=new Row(p);
            if(!summary.isBlank())row.setText(summary);
            if(click!=null){Class<?> cl=type("androidx.preference.Preference$OnPreferenceClickListener");invoke(p,"setOnPreferenceClickListener",cl,proxy(cl,a->{click.run();return true;}));}
            else invoke(p,"setSelectable",boolean.class,false);
            invoke(group,"addPreference",type("androidx.preference.Preference"),p);return row;
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    void close(){if(!host.isDestroyed()&&!host.isFinishing())host.finish();}
}
