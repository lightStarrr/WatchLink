package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import java.io.BufferedInputStream;
import java.util.*;
import java.util.zip.ZipFile;

/** 6.11.11: SleepSignsCard and SleepDayViewPageCard tags plus the exact bean callback shape. */
public final class OHealthSymbolResolver {
    public static final Set<String> DEVICE_TAGS=Set.of("DeviceInfoItem","MenuKeepAliveView","MenuWechatSettingView","MenuNotificationItem","MenuSportHealthView","MenuIWatchFluidItem","MenuClockView","MenuCalendarView","MenuSleepItem","MenuAboutItem","MenuMoreView");
    static Map<String,String> cached(android.content.Context app){
        var info=app.getApplicationInfo();List<String> sources=new ArrayList<>();sources.add(info.sourceDir);if(info.splitSourceDirs!=null)sources.addAll(List.of(info.splitSourceDirs));
        var cache=new ApkSymbolCache(app,"ohealth_ui");
        for(int version=26;version>=10;version--){
            var result=cache.read(ApkSymbolCache.fingerprint("ohealth-ui-v"+version,sources.toArray(new String[0])));
            if(!result.isEmpty())return available(result);
        }
        return Map.of();
    }
    public static Map<String,String> resolve(android.content.Context app)throws Exception {
        var info=app.getApplicationInfo();List<String> sources=new ArrayList<>();sources.add(info.sourceDir);if(info.splitSourceDirs!=null)sources.addAll(List.of(info.splitSourceDirs));
        return resolve(new ApkSymbolCache(app,"ohealth_ui"),sources.toArray(new String[0]));
    }
    public static Map<String,String> resolve(ApkSymbolCache cache,String... sources) throws Exception {
        String fp=ApkSymbolCache.fingerprint("ohealth-ui-v26",sources);
        Map<String,String> cached=cache==null?Map.of():cache.read(fp);
        if(cached.keySet().containsAll(REQUIRED)&&DEVICE_TAGS.stream().allMatch(t->cached.containsKey("DeviceMenu:"+t)&&(t.equals("DeviceInfoItem")||cached.containsKey("DeviceIcon:"+t)))) return available(cached);
        Map<String,Set<String>> candidates=new HashMap<>();
        Map<String,Set<String>> icons=new HashMap<>();
        Map<String,com.android.tools.smali.dexlib2.iface.ClassDef> homeClasses=new HashMap<>();
        Map<String,Map<String,String>> ecgBoolSetters=new HashMap<>();
        List<String[]> pendingEcgStyle=new ArrayList<>();
        OHealthPanelSymbols panelSymbols=new OHealthPanelSymbols();
        for(String tag:REQUIRED) candidates.put(tag,new HashSet<>());
        for(String tag:DEVICE_TAGS)candidates.put("DeviceMenu:"+tag,new HashSet<>());
        candidates.put("HrvRepository",new HashSet<>());
        candidates.put("WristTemperatureCard",new HashSet<>());
        for(String source:sources) try(ZipFile zip=new ZipFile(source)) {
            var entries=zip.entries();
            while(entries.hasMoreElements()) {
                var e=entries.nextElement(); if(!e.getName().matches("classes(?:[0-9]+)?\\.dex")) continue;
                try(var in=new BufferedInputStream(zip.getInputStream(e))) {
                    for(var cls:DexBackedDexFile.fromInputStream(null,in).getClasses()) {
                        panelSymbols.collect(cls);
                        OHealthEcgSymbols.collect(cls,candidates);
                        OHealthPhoneSymbols.collect(cls,candidates);
                        // OPPO 6.13.2 styles the ECG preview through IsNeedOffsets(false)
                        // instead of writing a boolean field directly from HealthServiceImpl.
                        if(cls.getType().equals("Lcom/heytap/health/core/widget/charts/EcgLineChart;"))for(var setter:cls.getMethods())
                            if(setter.getImplementation()!=null&&setter.getParameterTypes().equals(List.of("Z"))&&setter.getReturnType().equals("V")){
                                Set<String> fields=new HashSet<>();
                                for(var ins:setter.getImplementation().getInstructions())if(ins.getOpcode()==com.android.tools.smali.dexlib2.Opcode.IPUT_BOOLEAN
                                        &&ins instanceof ReferenceInstruction ref&&ref.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.FieldReference field
                                        &&field.getDefiningClass().equals(cls.getType()))fields.add(field.getName());
                                if(fields.size()==1)ecgBoolSetters.computeIfAbsent(cls.getType(),k->new HashMap<>()).put(setter.getName(),fields.iterator().next());
                            }
                        if(cls.getType().equals("Lcom/heytap/health/sleepcheck/jni/SleepAnalysisAlgorithm;"))
                            for(var m:cls.getMethods())if((m.getAccessFlags()&0x108)==0x108
                                    &&m.getReturnType().equals("Lcom/heytap/health/sleepcheck/result/SleepCheckAndSleepScoreResult;")
                                    &&m.getParameterTypes().equals(List.of("I","J","J","[S","[B","I","Lcom/heytap/health/sleepcheck/para/SnoreUserBean;","Lcom/heytap/health/sleepcheck/para/OsaResult;")))
                                candidates.get("SleepScoreAlgorithm").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+m.getName());

                        boolean home=cls.getType().startsWith("Lcom/heytap/health/main/card/");
                        for(var method:cls.getMethods())if(method.getReturnType().equals("V")&&method.getParameterTypes().equals(HOME_BIND_ARGS))home=true;
                        if(home)homeClasses.put(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'),cls);
                        for(var m:cls.getMethods())if(m.getParameterTypes().equals(List.of("Ljava/lang/Object;"))&&m.getReturnType().equals("V")&&m.getImplementation()!=null)for(var i:m.getImplementation().getInstructions())if(i instanceof ReferenceInstruction r&&r.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.FieldReference f&&f.getDefiningClass().equals("Lcom/heytap/health/device_settings/impl/R$drawable;"))icons.computeIfAbsent(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'),k->new HashSet<>()).add(f.getName());
                        List<String> callbacks=new ArrayList<>(); Set<String> tags=new HashSet<>();List<MethodReference> calls=new ArrayList<>();
                        for(var m:cls.getMethods()) if(m.getImplementation()!=null && m.getParameterTypes().isEmpty() && (m.getAccessFlags()&8)!=0) {
                            for(var i:m.getImplementation().getInstructions()) if(i instanceof ReferenceInstruction ref && ref.getReference() instanceof MethodReference call
                                    && cls.getType().startsWith("Lcom/heytap/health/wallet/utils/") && call.getName().equals("getAccount")
                                    && !m.getReturnType().equals("V"))
                                candidates.get("UiAccount").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+m.getName());
                        }
                        for(var method:cls.getMethods()) {
                            if(cls.getType().equals("Lcom/heytap/health/core/widget/charts/GluCombineChart;")
                                    &&(method.getAccessFlags()&8)==0&&method.getReturnType().equals("V")
                                    &&method.getParameterTypes().equals(List.of("Z","Z")))
                                candidates.get("HrvPreviewMode").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                            if(cls.getType().equals("Lcom/heytap/health/core/widget/charts/GluCombineChart;")
                                    &&(method.getAccessFlags()&8)==0&&method.getReturnType().equals("V")
                                    &&method.getParameterTypes().equals(List.of("Ljava/util/List;","Ljava/util/List;"))&&method.getImplementation()!=null){
                                Set<String> literals=new HashSet<>();
                                for(var ins:method.getImplementation().getInstructions())if(ins instanceof ReferenceInstruction ref&&ref.getReference() instanceof StringReference text)literals.add(text.getString());
                                if(literals.containsAll(Set.of("lineData","candleData")))candidates.get("HrvPreviewData").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                            }
                            if(cls.getType().equals("Landroidx/compose/ui/platform/ComposeView;")&&method.getName().equals("setContent")&&method.getImplementation()!=null)
                                for(var ins:method.getImplementation().getInstructions())if(ins instanceof ReferenceInstruction ref&&ref.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.FieldReference field){
                                    String key=field.getType().equals("Landroidx/compose/runtime/MutableState;")?"DeviceBatteryContent":field.getType().equals("Z")?"DeviceBatteryAttach":null;
                                    if(key!=null)candidates.get(key).add(field.getDefiningClass().substring(1,field.getDefiningClass().length()-1).replace('/','.')+"#"+field.getName());
                                }

                            if(method.getImplementation()!=null)for(var ins:method.getImplementation().getInstructions())if(ins instanceof ReferenceInstruction ref&&ref.getReference() instanceof StringReference str) {
                                if(str.getString().equals("Sync all when home tab pull to refresh") && cls.getType().equals("Lcom/heytap/health/home/HomeFragment;") && method.getParameterTypes().isEmpty() && method.getReturnType().equals("V") && (method.getAccessFlags()&8)==0)
                                    candidates.get("HomePullRefresh").add("com.heytap.health.home.HomeFragment#"+method.getName());
                                if(str.getString().equals("Self")&&method.getName().equals("toString"))for(var f:cls.getFields())if(f.getName().equals("INSTANCE")&&f.getType().equals(cls.getType()))candidates.get("DeviceSelfEvent").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                                if(method.getName().equals("<init>")&&cls.getType().startsWith("Lcom/heytap/health/device/tab/itemview/")&&Set.of("DeviceInfoItem","MenuNotificationItem","MenuSportHealthView","MenuMoreView").contains(str.getString()))candidates.get("DeviceItems").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                                if(str.getString().equals("FlexItemMetadata(group=")&&method.getName().equals("toString"))candidates.get("DeviceItemMetadata").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                                String declaring=cls.getType().substring(1,cls.getType().length()-1).replace('/','.');
                                if(str.getString().startsWith("com.heytap.health.device.tab.itemview.wearable.DeviceInfoItem.updateDeviceConnectState.<anonymous>")&&cls.getInterfaces().contains("Lkotlin/jvm/functions/Function2;"))
                                    candidates.get("DeviceBatteryRenderer").add(declaring);

                                if(str.getString().equals("refreshView by ")&&cls.getType().equals("Lcom/heytap/health/device/tab/controller/DeviceTabAdapterController;")&&method.getReturnType().equals("V")&&method.getParameterTypes().size()==1)candidates.get("DeviceRefresh").add(declaring+"#"+method.getName());
                                if(str.getString().equals("null cannot be cast to non-null type com.heytap.health.device.tab.bean.WearableDevice")&&method.getParameterTypes().isEmpty()&&method.getReturnType().startsWith("L"))candidates.get("DeviceWrapper").add(method.getReturnType().substring(1,method.getReturnType().length()-1).replace('/','.'));
                                if(str.getString().equals("getTrackPointsFromMapData begin")&&method.getParameterTypes().equals(List.of("Ljava/lang/String;","I","Ljava/lang/String;","Z","Z"))&&method.getReturnType().equals("Ljava/util/ArrayList;"))candidates.get("SportGpsRead").add(declaring+"#"+method.getName());
                                if(str.getString().startsWith("fetch wrist history stat data end"))for(var field:cls.getFields())if(field.getType().equals("Z"))candidates.get("WristStatMapper").add(declaring+"#"+method.getName());
                                if(str.getString().startsWith("fetch wrist LastData end"))candidates.get("WristLastMapper").add(declaring+"#"+method.getName());
                                if(str.getString().contains("save sport record pb file error")&&method.getReturnType().equals("Ljava/lang/String;")&&method.getParameterTypes().equals(List.of("Ljava/lang/String;","[B")))
                                    candidates.get("SportFileWrite").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                                if(str.getString().contains("Parse sport record file to PB error")&&method.getReturnType().equals("Lcom/heytap/databaseengine/model/OneTimeSport;")&&method.getParameterTypes().equals(List.of("Ljava/lang/String;")))
                                    candidates.get("SportFileRead").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                            }

                            if(cls.getType().startsWith("Landroidx/")&&method.getImplementation()!=null&&method.getParameterTypes().equals(List.of("Ljava/lang/String;"))&&method.getReturnType().equals("Landroidx/sqlite/SQLiteStatement;"))
                                candidates.get("SqlPrepare").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                            if(method.getParameterTypes().stream().map(Object::toString).collect(java.util.stream.Collectors.toList()).equals(List.of("J","J","I","Lcom/heytap/health/hrv/hrv/util/HrvDataType;"))
                                    && method.getReturnType().equals("Lio/reactivex/rxjava3/core/Observable;"))
                                candidates.get("HrvRepository").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+method.getName());
                            if(method.getReturnType().equals("V") && method.getParameterTypes().size()==1
                                    && method.getParameterTypes().get(0).toString().equals("Lcom/heytap/health/sleep/bean/SleepDayBean;")) callbacks.add(method.getName());
                            if(method.getImplementation()!=null) for(var instruction:method.getImplementation().getInstructions())
                                if(instruction instanceof ReferenceInstruction ref) {
                                    if(ref.getReference() instanceof StringReference str && candidates.containsKey(str.getString()))tags.add(str.getString());
                                    if(ref.getReference() instanceof MethodReference call)calls.add(call);
                                }
                        }
                        if(cls.getType().equals("Lcom/heytap/health/device/tab/NewDeviceFragment;"))for(var m:cls.getMethods())if(m.getParameterTypes().isEmpty()&&m.getReturnType().equals("V")&&m.getImplementation()!=null)for(var ins:m.getImplementation().getInstructions())if(ins instanceof ReferenceInstruction r&&r.getReference() instanceof MethodReference call&&call.getDefiningClass().endsWith("/OTAUpgradeService;")&&call.getParameterTypes().isEmpty()&&call.getReturnType().equals("V"))candidates.get("DeviceResumeWork").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+m.getName());
                        // R8 inlines many constructors into NewDeviceFragment. Track register
                        // identity through NEW_INSTANCE and constructor calls, not instruction proximity.
                        for(var m:cls.getMethods())if(m.getImplementation()!=null){
                            Map<Integer,String> allocated=new HashMap<>(),strings=new HashMap<>();
                            for(var ins:m.getImplementation().getInstructions()){
                                if(ins instanceof ReferenceInstruction r&&ins instanceof com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction reg){
                                    if(ins.getOpcode()==com.android.tools.smali.dexlib2.Opcode.NEW_INSTANCE&&r.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.TypeReference t)allocated.put(reg.getRegisterA(),t.getType());
                                    if(r.getReference() instanceof StringReference t)strings.put(reg.getRegisterA(),t.getString());
                                }
                                if(ins instanceof ReferenceInstruction r&&r.getReference() instanceof MethodReference call&&call.getName().equals("<init>")&&call.getParameterTypes().equals(List.of("Ljava/lang/String;","Lcom/heytap/health/device/tab/controller/DeviceTabAdapterController;"))&&ins instanceof com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction regs){
                                    String tag=strings.get(regs.getRegisterD());
                                    String type=allocated.get(regs.getRegisterC());
                                    if(type==null&&m.getName().equals("<init>")){
                                        type=cls.getType();
                                    }
                                    if(type!=null&&tag!=null&&DEVICE_TAGS.contains(tag)){
                                        candidates.get("DeviceMenu:"+tag).add(type.substring(1,type.length()-1).replace('/','.'));
                                    }
                                }
                            }
                        }
                        boolean itemBase=false;for(var m:cls.getMethods())if(m.getName().equals("<init>")&&m.getImplementation()!=null)for(var i:m.getImplementation().getInstructions())if(i instanceof ReferenceInstruction r&&r.getReference() instanceof StringReference text&&text.getString().equals("tab_"))itemBase=true;
                        if(itemBase)for(var m:cls.getMethods())if(m.getReturnType().equals("V")&&m.getParameterTypes().isEmpty()&&m.getImplementation()!=null){
                            Map<Integer,Integer> constants=new HashMap<>();for(var i:m.getImplementation().getInstructions()){
                                if(i instanceof com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction n&&i instanceof com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction r)constants.put(r.getRegisterA(),n.getNarrowLiteral());
                                if(i instanceof ReferenceInstruction r&&r.getReference() instanceof MethodReference call&&call.getParameterTypes().equals(List.of(cls.getType(),"Z"))&&i instanceof com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction registers){
                                    Integer flag=constants.get(registers.getRegisterE());if(flag!=null&&(flag==0||flag==1))candidates.get(flag==0?"DeviceItemShow":"DeviceItemHide").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+m.getName());
                                }
                            }
                        }
                        // Native thumbnail initializer writes exactly one EcgLineChart boolean
                        // and configures axes/drag; resolve its border flag without naming R8 fields.
                        if(cls.getType().equals("Lcom/heytap/health/export/HealthServiceImpl;"))for(var m:cls.getMethods())
                            if(m.getParameterTypes().equals(List.of("Lcom/heytap/health/core/widget/charts/EcgLineChart;"))&&m.getReturnType().equals("V")&&m.getImplementation()!=null){
                                boolean drag=false,axis=false;Set<String> flags=new HashSet<>();List<String> boolSetters=new ArrayList<>();
                                for(var ins:m.getImplementation().getInstructions())if(ins instanceof ReferenceInstruction ref){
                                    if(ref.getReference() instanceof MethodReference call){
                                        drag|=call.getName().equals("setDragEnabled");axis|=call.getName().equals("setYAxisMinimum");
                                        if(call.getDefiningClass().equals("Lcom/heytap/health/core/widget/charts/EcgLineChart;")
                                                &&call.getParameterTypes().equals(List.of("Z"))&&call.getReturnType().equals("V"))boolSetters.add(call.getName());
                                    }
                                    if(ins.getOpcode()==com.android.tools.smali.dexlib2.Opcode.IPUT_BOOLEAN&&ref.getReference() instanceof com.android.tools.smali.dexlib2.iface.reference.FieldReference field&&field.getDefiningClass().equals("Lcom/heytap/health/core/widget/charts/EcgLineChart;"))flags.add(field.getName());
                                }
                                if(drag&&axis&&flags.size()==1){candidates.get("EcgPreviewBorder").add(flags.iterator().next());candidates.get("EcgPreviewStyle").add("com.heytap.health.export.HealthServiceImpl#"+m.getName());}
                                else if(drag&&axis&&flags.isEmpty()&&!boolSetters.isEmpty())
                                    pendingEcgStyle.add(new String[]{m.getName(),String.join(",",new LinkedHashSet<>(boolSetters))});
                            }
                        Set<String> fields=new HashSet<>(); for(var field:cls.getFields()) {
                            fields.add(field.getType());
                            if((field.getAccessFlags()&8)==0&&cls.getType().equals("Lcom/heytap/health/healthecg/view/ECGChart;")&&field.getType().equals("Ljava/util/ArrayList;"))
                                candidates.get("EcgPoints").add(field.getName());
                            if((field.getAccessFlags()&8)==0&&cls.getType().equals("Lcom/heytap/health/healthecg/ui/ECGDetailHorizontalActivity;")&&field.getType().equals("F"))
                                candidates.get("EcgHorizontalOffset").add(field.getName());
                        }
                        if(tags.contains("WristTemperatureCard")&&fields.contains("Lcom/heytap/health/wrist_temperature/viewmodel/WristHistoryViewModel;")
                                &&fields.contains("Lcom/heytap/databaseengine/model/wristtemperature/WristTemperatureStat;"))
                            candidates.get("WristTemperatureCard").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                        if(cls.getType().startsWith("Lcom/heytap/health/operation/ecg/data/")&&fields.contains("Ljava/util/ArrayList;"))for(var method:cls.getMethods())if(method.getName().equals("onBindViewHolder")&&method.getParameterTypes().size()==4)candidates.get("EcgPreview").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                        if(tags.contains("HRVCard")||tags.contains("WristTemperatureCard"))for(var call:calls)
                            if(call.getReturnType().equals("Z")&&call.getParameterTypes().stream().map(Object::toString).collect(java.util.stream.Collectors.toList()).equals(List.of("Lcom/heytap/health/healthbase/ability/DevicesAbilityEnum;")))
                                candidates.get("DevicesAbility").add(call.getDefiningClass().substring(1,call.getDefiningClass().length()-1).replace('/','.')+"#"+call.getName());
                        if(tags.contains("HRVCard")&&fields.contains("Lcom/heytap/health/hrv/viewmodel/StressDataChartVM;"))
                            candidates.get("HRVCard").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                        if(tags.contains("HrvDetailRepository")&&cls.getType().startsWith("Lcom/heytap/health/hrv/model/")&&!cls.getType().contains("$")&&calls.stream().anyMatch(c->c.getDefiningClass().equals("Lcom/heytap/databaseengine/api/SportHealthDataAPI;")&&c.getName().equals("getInstance")))
                            candidates.get("HrvDetailRepository").add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.'));
                        if(callbacks.size()==1) for(String tag:tags) {
                            if(!tag.equals("SleepSignsCard")&&!tag.equals("SleepDayViewPageCard"))continue;
                            String anchor=tag.equals("SleepSignsCard")?"Lcom/heytap/health/sleep/day/viewmodel/SignsViewModel;":"Lcom/heytap/health/sleep/day/view/SleepDayViewPage2;";
                            if(fields.contains(anchor)) candidates.get(tag).add(cls.getType().substring(1,cls.getType().length()-1).replace('/','.')+"#"+callbacks.get(0));
                        }
                    }
                }
            }
        }
        for(String[] pending:pendingEcgStyle)for(String setter:pending[1].split(",")) {
            String field=ecgBoolSetters.getOrDefault("Lcom/heytap/health/core/widget/charts/EcgLineChart;",Map.of()).get(setter);
            if(field!=null){candidates.get("EcgPreviewBorder").add(field);candidates.get("EcgPreviewStyle").add("com.heytap.health.export.HealthServiceImpl#"+pending[0]);break;}
        }
        if(candidates.get("WristTemperatureCard").size()==1&&candidates.get("HRVCard").size()==1) {
            var wrist=homeClasses.get(candidates.get("WristTemperatureCard").iterator().next());
            var hrv=homeClasses.get(candidates.get("HRVCard").iterator().next());
            if(wrist!=null&&hrv!=null&&Objects.equals(wrist.getSuperclass(),hrv.getSuperclass())
                    &&wrist.getSuperclass()!=null&&!wrist.getSuperclass().equals("Ljava/lang/Object;")) {
                String baseName=wrist.getSuperclass().substring(1,wrist.getSuperclass().length()-1).replace('/','.');
                var base=homeClasses.get(baseName);
                if(base!=null) {
                    candidates.get("HomeBaseCard").add(baseName);
                    Set<String> binds=new LinkedHashSet<>();
                    for(var m:base.getMethods())if(m.getReturnType().equals("V")) {
                        if(m.getParameterTypes().equals(HOME_BIND_ARGS))binds.add(m.getName());
                        if(m.getParameterTypes().isEmpty()&&(m.getAccessFlags()&(1|8|1024))==(1|1024))candidates.get("HomeBaseCardRefresh").add(m.getName());
                    }
                    List<com.android.tools.smali.dexlib2.iface.ClassDef> cards=new ArrayList<>();
                    for(var c:homeClasses.values())if(c.getType().startsWith("Lcom/heytap/health/main/card/")&&!c.getType().contains("$")
                            &&(c.getAccessFlags()&1024)==0&&base.getType().equals(c.getSuperclass())) {
                        candidates.get("HomeCardClasses").add(c.getType().substring(1,c.getType().length()-1).replace('/','.'));
                        cards.add(c);
                    }
                    // 6.13.2 exposes bind/mode overloads with the same ViewHolder signature;
                    // the real bind method is the one overridden by the home cards.
                    if(binds.size()==1)candidates.get("HomeBaseCardBind").add(binds.iterator().next());
                    else if(!binds.isEmpty()){String chosen=null;int best=-1;
                        for(String name:binds){int count=0;for(var c:cards)for(var m:c.getMethods())
                            if(m.getName().equals(name)&&m.getParameterTypes().equals(HOME_BIND_ARGS)){count++;break;}
                            if(count>best){best=count;chosen=name;}}
                        if(chosen!=null)candidates.get("HomeBaseCardBind").add(chosen);
                    }
                }
            }
        }
        panelSymbols.finish(candidates);
        Map<String,String> result=new HashMap<>();
        for(var e:candidates.entrySet()) result.put(e.getKey(),(e.getKey().equals("SqlPrepare")||e.getKey().equals("DeviceItems")||e.getKey().equals("HomeCardClasses"))&&!e.getValue().isEmpty()?String.join(";",new TreeSet<>(e.getValue())):e.getValue().size()==1?e.getValue().iterator().next():"!unavailable");
        Set<String> deviceClasses=new TreeSet<>();
        for(String tag:DEVICE_TAGS){String name=result.get("DeviceMenu:"+tag);if(name!=null&&!name.startsWith("!"))deviceClasses.add(name);}
        result.put("DeviceItems",String.join(";",deviceClasses));
        for(String tag:DEVICE_TAGS){Set<String> values=icons.get(result.get("DeviceMenu:"+tag));if(values!=null&&values.size()==1)result.put("DeviceIcon:"+tag,values.iterator().next());}
        if(cache!=null)cache.write(fp,result); return available(result);
    }
    private static final List<String> HOME_BIND_ARGS=List.of("Landroidx/recyclerview/widget/RecyclerView$ViewHolder;","I","Landroid/content/Context;");
    static final Set<String> REQUIRED=Collections.unmodifiableSet(java.util.stream.Stream.concat(java.util.stream.Stream.concat(OHealthPanelSymbols.KEYS.stream(),java.util.stream.Stream.concat(OHealthEcgSymbols.KEYS.stream(),OHealthPhoneSymbols.KEYS.stream())),Set.of("SleepScoreAlgorithm","HrvPreviewMode","HrvPreviewData","HomePullRefresh","HomeBaseCard","HomeBaseCardBind","HomeBaseCardRefresh","HomeCardClasses","SleepSignsCard","SleepDayViewPageCard","UiAccount","WristTemperatureCard","HrvRepository","HRVCard","HrvDetailRepository","DevicesAbility","SqlPrepare","EcgPoints","EcgHorizontalOffset","EcgPreview","EcgPreviewBorder","EcgPreviewStyle","SportFileWrite","SportFileRead","SportGpsRead","DeviceRefresh","DeviceWrapper","DeviceItems","DeviceItemShow","DeviceItemHide","DeviceSelfEvent","DeviceResumeWork","DeviceItemMetadata","DeviceBatteryContent","DeviceBatteryAttach","DeviceBatteryRenderer","WristStatMapper","WristLastMapper").stream()).collect(java.util.stream.Collectors.toSet()));
    private static Map<String,String> available(Map<String,String> cached) {
        Map<String,String> result=new HashMap<>(cached);result.values().removeIf(v->v.startsWith("!"));return result;
    }
    private OHealthSymbolResolver() {}
}
