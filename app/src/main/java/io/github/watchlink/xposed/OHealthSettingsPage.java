package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.reflect.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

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
    static final class Loading {
        private View view;
        private boolean hidden;
        void hide(){
            hidden=true;
            try{if(view!=null&&view.getParent() instanceof ViewGroup p)p.removeView(view);}catch(Exception ignored){}
        }
    }
    Loading showLoading(){
        Loading handle=new Loading();
        View decor=host.getWindow().getDecorView();
        int[] tries={0};
        Runnable[] attempt=new Runnable[1];
        attempt[0]=()->{
            if(host.isDestroyed()||host.isFinishing()||handle.hidden)return;
            try{
                Object view=type("androidx.fragment.app.Fragment").getMethod("getView").invoke(fragment);
                if(view instanceof View root){
                    View recycler=findRecycler(root);
                    if(recycler!=null&&recycler.getParent() instanceof FrameLayout parent){
                        FrameLayout overlay=new FrameLayout(host);
                        overlay.setTag("watchlink_loading");
                        LinearLayout box=new LinearLayout(host);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setGravity(Gravity.CENTER_HORIZONTAL);
                        float density=host.getResources().getDisplayMetrics().density;
                        try{
                            Class<?> lv=type("com.coui.appcompat.progressbar.COUILoadingView");
                            View spinner=(View)lv.getConstructor(Context.class).newInstance(host);
                            int size=(int)(24*density+0.5f);
                            lv.getMethod("setWidth",int.class).invoke(spinner,size);
                            lv.getMethod("setHeight",int.class).invoke(spinner,size);
                            box.addView(spinner);
                        }catch(Exception|LinkageError ignored){}
                        TextView text=new TextView(host);
                        text.setText("正在加载…");
                        text.setTextSize(14);
                        text.setTextColor(0x4D000000);
                        box.addView(text);
                        overlay.addView(box,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.CENTER));
                        parent.addView(overlay,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                        handle.view=overlay;
                        if(handle.hidden)parent.removeView(overlay);
                        return;
                    }
                }
            }catch(Exception ignored){}
            if(++tries[0]<100)decor.postDelayed(attempt[0],30);
        };
        attempt[0].run();
        return handle;
    }
    void searchBar(String hint,Consumer<String> onChange){
        View decor=host.getWindow().getDecorView();
        int[] tries={0};
        Runnable[] attempt=new Runnable[1];
        attempt[0]=()->{
            if(host.isDestroyed()||host.isFinishing())return;
            try{
                Object view=type("androidx.fragment.app.Fragment").getMethod("getView").invoke(fragment);
                if(view instanceof View root&&root.isLaidOut()&&root.getWidth()>0&&attachSearch(root,hint,onChange))return;
            }catch(Exception ignored){}
            if(++tries[0]<80)decor.postDelayed(attempt[0],50);
        };
        attempt[0].run();
    }
    private boolean attachSearch(View root,String hint,Consumer<String> onChange){
        try{
            if(root.findViewWithTag("watchlink_search_bar")!=null)return true;
            View recycler=findRecycler(root);
            if(recycler==null||!(recycler.getParent() instanceof FrameLayout parent))return false;
            Class<?> barType=type("com.coui.appcompat.searchview.COUISearchBar");
            View bar=(View)barType.getConstructor(Context.class).newInstance(host);
            bar.setTag("watchlink_search_bar");
            barType.getMethod("setSearchAnimateType",int.class).invoke(bar,1);
            barType.getMethod("setSearchBarContentDesc",String.class).invoke(bar,hint);
            int displayId=0;
            try{if(host.getDisplay()!=null)displayId=host.getDisplay().getDisplayId();}catch(Exception ignored){}
            if(displayId!=0){
                try{barType.getMethod("setIsDrawableMaterialEffect",boolean.class).invoke(bar,true);}catch(Exception ignored){}
            }
            EditText edit=(EditText)barType.getMethod("getSearchEditText").invoke(bar);
            edit.setHint(hint);
            edit.addTextChangedListener(new TextWatcher(){
                @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                @Override public void onTextChanged(CharSequence s,int start,int before,int count){}
                @Override public void afterTextChanged(Editable s){onChange.accept(s==null?"":s.toString());}
            });
            bar.setOnClickListener(v->{
                try{
                    barType.getMethod("changeStateImmediately",int.class).invoke(bar,1);
                    barType.getMethod("openSoftInput",boolean.class).invoke(bar,true);
                }catch(Exception ignored){}
            });
            Object button=barType.getMethod("getFunctionalButton").invoke(bar);
            if(button instanceof TextView buttonView)buttonView.setOnClickListener(v->{
                edit.setText("");
                try{
                    barType.getMethod("openSoftInput",boolean.class).invoke(bar,false);
                    barType.getMethod("changeStateImmediately",int.class).invoke(bar,0);
                }catch(Exception ignored){}
            });
            Object clear=barType.getMethod("getQuickDeleteButton").invoke(bar);
            if(clear instanceof View clearView)clearView.setOnClickListener(v->edit.setText(""));
            float density=host.getResources().getDisplayMetrics().density;
            int barHeight=(int)(50*density+0.5f);
            int barTopGap=(int)(8*density+0.5f);
            int barBottomGap=(int)(4*density+0.5f);
            int inset=recycler.getPaddingTop();
            if(recycler instanceof ViewGroup rg)rg.setClipToPadding(false);
            recycler.setPadding(recycler.getPaddingLeft(),barTopGap+barHeight+barBottomGap,
                    recycler.getPaddingRight(),recycler.getPaddingBottom());
            FrameLayout.LayoutParams barLp=new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,barHeight);
            barLp.gravity=android.view.Gravity.TOP;
            barLp.topMargin=inset+barTopGap;
            parent.addView(bar,barLp);
            Runnable applyClip=()->{
                int height=recycler.getHeight();
                if(height>0)recycler.setClipBounds(new android.graphics.Rect(0,Math.min(inset+barTopGap,height),recycler.getWidth(),height));
            };
            recycler.post(applyClip);
            recycler.addOnLayoutChangeListener((v,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->applyClip.run());
            return true;
        }catch(Exception|LinkageError ignored){return false;}
    }
    private View findRecycler(View root){
        try{
            Class<?> recycler=type("androidx.recyclerview.widget.RecyclerView");
            if(recycler.isInstance(root))return root;
            if(root instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++){
                View found=findRecycler(group.getChildAt(i));
                if(found!=null)return found;
            }
        }catch(Exception ignored){}
        return null;
    }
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
