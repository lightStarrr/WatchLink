package io.github.watchlink.xposed;
import android.view.*;
import android.widget.*;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import java.lang.reflect.Field;
import java.util.*;
/** Captures only presentation properties touched by the device projection. */
final class DeviceViewState {
 private final List<Runnable> restores=new ArrayList<>();
 DeviceViewState(View root)throws ReflectiveOperationException{capture(root);}
 private void capture(View v)throws ReflectiveOperationException{
  ViewGroup.LayoutParams layout=v.getLayoutParams();int width=layout==null?0:layout.width,height=layout==null?0:layout.height;
  if(layout!=null)restores.add(()->{layout.width=width;layout.height=height;v.setLayoutParams(layout);});
  int visibility=v.getVisibility();boolean clickable=v.isClickable(),enabled=v.isEnabled();CharSequence desc=v.getContentDescription();
  Field f=View.class.getDeclaredField("mListenerInfo");f.setAccessible(true);Object info=f.get(v);View.OnClickListener click=null;
  if(info!=null){Field c=info.getClass().getDeclaredField("mOnClickListener");c.setAccessible(true);click=(View.OnClickListener)c.get(info);}final View.OnClickListener original=click;
  restores.add(()->{v.setVisibility(visibility);v.setOnClickListener(original);v.setClickable(clickable);v.setEnabled(enabled);v.setContentDescription(desc);});
  if(v instanceof TextView t){CharSequence text=t.getText();ColorStateList colors=t.getTextColors();restores.add(()->{t.setText(text);t.setTextColor(colors);});}
  if(v instanceof ImageView i){Drawable drawable=i.getDrawable();ImageView.ScaleType scale=i.getScaleType();restores.add(()->{i.setImageDrawable(drawable);i.setScaleType(scale);});}
  if(v instanceof ViewGroup g)for(int i=0;i<g.getChildCount();i++)capture(g.getChildAt(i));
 }
 void restore(){restores.forEach(Runnable::run);}
}
