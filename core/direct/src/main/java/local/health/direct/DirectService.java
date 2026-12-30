package local.health.direct;

import android.app.*;
import android.app.job.JobParameters;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.*;
import android.provider.Settings;
import java.util.concurrent.Executor;
import java.util.Arrays;
import local.health.link.Radio;
import local.health.direct.RunPlan.Signal;
import local.health.protocol.*;
import local.health.storage.*;

/** User-started foreground session. A boot restart also requires prior opt-in and a matching ticket. */
public final class DirectService extends Service implements Radio.Listener {
    /** In-process application dependency only. Never accept a queue or path from an Intent. */
    public interface QueueOwner { SyncQueue directQueue(); }
    static final String AUTO="local.health.direct.AUTO", ONCE="local.health.direct.ONCE";
    static final String STARTED="started";
    static final String RESTORE="restore";
    static final String AFTER_UNLOCK="afterUnlock", FROM_BOOT="fromBoot";
    private static final String STOP="local.health.direct.STOP";
    private static final String CHANNEL="direct-link";
    static volatile DirectService active;
    static volatile RunPlan.Status status=new RunPlan.Status("OFF");
    static volatile Runnable observer;
    static boolean running() {
        var service=active;
        return service!=null ? !service.closing : ColdReceive.busy();
    }
    private volatile boolean closing;
    private boolean closed, phone;
    private RunPlan plan;
    private SyncJobs jobs;
    private SyncQueue queue;
    private AlarmManager.OnAlarmListener alarm;
    private BroadcastReceiver wakeEvents;
    private BroadcastReceiver proximity;
    private BacklogWake backlogWake;
    private BroadcastReceiver powerRemoved;
    private PowerPause powerPause;
    private Runnable awakeDeadline;
    private byte[] ticket;
    private long registeredStart;
    private long requestedStart;
    private volatile boolean stopRequested;
    private AutoCloseable subscription;
    private Radio radio;
    private DirectJob.Task current;
    private SyncTiming timing;
    private boolean windowOpen;
    private boolean events;
    private final Runnable changedTail=()->driveEvents(Signal.INSERT);
    private RunPlan.Window admission;
    private volatile String trigger="NONE";
    private volatile String attemptInfo="NONE";
    String attemptInfo() { return attemptInfo; }
    private volatile String discoveryInfo="NONE_NONE";
    String discoveryInfo() { return discoveryInfo; }
    private volatile String intervals="";
    String intervals() { return intervals; }
    private volatile String routeInfo="";
    String routeInfo() { return routeInfo; }
    // Relative delay only. Executor entry is observable on the API 37 listener path.
    private long dispatch=-1;
    private volatile String delays="NA/NA";
    String delays() { return delays; }
    String trigger() { return trigger; }
    private volatile String phase="START";
    static String progress() {
        var service=active;
        if (service==null && ColdReceive.busy()) return "Резервный приём";
        return service==null?"Запуск обмена…":RunPlan.Status.progress(service.phone,service.phase);
    }

    static void recoveryStatus(boolean receiving) {
        Connection.MAIN.post(()->{
            if (active!=null || receiving!=ColdReceive.busy()) return;
            if (receiving || "RECOVERING".equals(status.state())) publish(receiving?"RECOVERING":"PAUSED");
        });
    }
    private final Runnable timeout=this::checkDeadline;

    private void checkDeadline() {
        if (!windowOpen) return;
        long left=admission==null ? 0 : admission.remainingMs();
        if (left<=0 || !Connection.IO.postDelayed(timeout,left)) finish("TIMEOUT_"+phase);
    }

    private void observeExternalPower() {
        var expected=admission;
        var receiver=new BroadcastReceiver() {
            @Override public void onReceive(Context context,Intent intent) {
                if (powerRemoved!=this || !windowOpen || admission!=expected) return;
                if (!Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) return;
                expected.externalPower(false);
                finish("EXPIRED");
            }
        };
        try {
            registerReceiver(receiver,new IntentFilter(Intent.ACTION_POWER_DISCONNECTED),
                null,Connection.IO,Context.RECEIVER_NOT_EXPORTED);
            powerRemoved=receiver;
            expected.externalPower(getSystemService(BatteryManager.class).isCharging());
        } catch (RuntimeException unavailable) {
            expected.externalPower(false);
        }
    }
    private final Runnable manualLimit=()->shutdown("EXPIRED");

    private static void publish(String value) {
        publish(new RunPlan.Status(value));
    }

    private static void publish(RunPlan.Status value) {
        status=value;
        if (BuildConfig.DEBUG) Connection.MAIN.post(()->publishDebugLabel(value));
        Connection.MAIN.post(()->{ Runnable listener=observer; if (listener!=null) listener.run(); });
    }

    private static void publishDebugLabel(RunPlan.Status value) {
        if (BuildConfig.DEBUG) {
            if (value!=status) return;
            var service=active;
            String label=switch(value.state()) {
                case "STARTING" -> "Запуск обмена…";
                case "RECOVERING" -> "Резервный приём";
                case "PAUSED" -> SyncIndicator.PAUSED;
                case "RUNNING" -> progress();
                case "LISTENING" -> "Готов к приёму с часов";
                case "WAIT_LINK" -> "Записи сохранены · ждём связи";
                case "BT_PAUSED" -> "Ждём Bluetooth";
                case "SCHEDULED" -> {
                    if (service==null || !running()) yield "Обмен выключен";
                    String time=android.text.format.DateFormat.getTimeFormat(service).format(new java.util.Date(value.slot()));
                    String prefix=switch(value.previous()==null?"":value.previous()) {
                        case "BT_PAUSED" -> "Нет Bluetooth · повтор в ";
                        case "TIMEOUT_READY" -> "Следующий приём в ";
                        case "TIMEOUT_SCAN" -> value.repeatedSearch()?"Телефон не найден · повтор в ":"Повтор в ";
                        case "JOB_DEFERRED","EXPIRED" -> "Отложено до ";
                        case "LOW_POWER" -> "Низкий заряд · повтор в ";
                        case "POWER_UNKNOWN" -> "Заряд неизвестен · повтор в ";
                        default -> value.retryPlanned()?"Повтор в ":"Автообмен · план на ";
                    };
                    yield prefix+time;
                }
                case "EMPTY" -> running()?"Автообмен · ждём записи":"Очередь пуста";
                case "POWER_WAIT" -> "Ждём заряд выше 20%";
                case "LOW_POWER" -> "Заряд не выше 20% · обмен остановлен";
                case "POWER_UNKNOWN" -> "Заряд неизвестен · обмен остановлен";
                case "EVENT_RECEIVED" -> "Изменения приняты · обмен выключен";
                case "EVENT_DUPLICATE" -> "Принято ранее · без дублей";
                case "EVENT_ACK" -> "Пакет подтверждён · обмен выключен";
                case "OFF" -> "Обмен выключен";
                default -> SyncIndicator.INSTANCE.stopped(value.state());
            };
            SyncIndicator.INSTANCE.publish(label);
        }
    }

    static void stop() {
        var service=active;
        ColdReceive.cancel(0,true);
        if (service!=null) {
            service.stopRequested=true;
            service.closing=true;
            // Withdraw Android's pending redelivery before waiting for the IO thread.
            service.stopSelf();
            Connection.IO.post(()->service.shutdown("OFF"));
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent,int flags,int id) {
        String action=intent==null?null:intent.getAction();
        if (STOP.equals(action)) {
            long expected=intent.getLongExtra(STARTED,0);
            if (active==this) {
                if (requestedStart==expected) stop();
            } else if (active==null && expected>0) {
                // A notification action can be delivered to a new process.
                ColdReceive.cancel(expected,false);
                Connection.IO.post(()->{
                    boolean done=withdraw(this,expected);
                    if (active==null) publish(done?"OFF":"STOP_UNCONFIRMED");
                    stopSelfResult(id);
                });
            } else stopSelfResult(id);
            return START_NOT_STICKY;
        }
        if (active!=null || closing) return START_NOT_STICKY;
        boolean automatic=AUTO.equals(action);
        long start=automatic?intent.getLongExtra(STARTED,0):0;
        boolean redelivered=(flags & START_FLAG_REDELIVERY)!=0;
        try {
            phone=Connection.isPhone(this);
            boolean remember=automatic && intent.getBooleanExtra(AFTER_UNLOCK,false);
            boolean reboot=automatic && intent.getBooleanExtra(FROM_BOOT,false);
            boolean restore=automatic && intent.getBooleanExtra(RESTORE,false);
            boolean personal=!BuildConfig.DEBUG;
            if ((restore && (!personal || reboot || remember)) || (personal && !automatic))
                throw new IllegalStateException();
            if ((flags & START_FLAG_RETRY)!=0 || (!automatic && redelivered) ||
                    (automatic && !RunPlan.validAutoStart(start,redelivered,remember,reboot,
                        getApplicationContext() instanceof SyncJobs.FirstWindow,intent.hasExtra(STARTED))))
                throw new IllegalStateException();
            if (Enrollment.inProgress() || (!automatic && !ONCE.equals(action)) || !Connection.allowed(this,phone))
                throw new IllegalStateException();
            var nm=getSystemService(NotificationManager.class);
            var channel=new NotificationChannel(CHANNEL,"Защита данных",NotificationManager.IMPORTANCE_LOW);
            channel.enableVibration(false);
            channel.setSound(null,null);
            nm.createNotificationChannel(channel);
            int options=PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT;
            var open=PendingIntent.getActivity(this,0,new Intent(this,LinkActivity.class),options);
            var stop=PendingIntent.getService(this,1,new Intent(this,DirectService.class).setAction(STOP)
                .putExtra(STARTED,start),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_CANCEL_CURRENT);
            var note=new Notification.Builder(this,CHANNEL).setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("Private Health")
                .setContentText(phone?"Доступ для ваших часов разрешён":"Доступ для вашего телефона разрешён")
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon)null,"Приостановить доступ",stop).build())
                .build();
            startForeground(439,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            requestedStart=start;
            active=this;
            ColdReceive.cancel(0,false);
            publish("STARTING");
            Connection.IO.post(()->initialize(automatic,start,redelivered,remember,reboot,restore,personal));
            if (start>0) return START_REDELIVER_INTENT;
        } catch (RuntimeException failure) {
            publish("BLOCKED");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private boolean live() { return active==this && !closing && !closed; }

    static SyncQueue queueFor(Context context) {
        return context.getApplicationContext() instanceof QueueOwner owner
            ? owner.directQueue() : Vault.Companion.open(context).getSync();
    }

    // Called only on the link thread. A delayed command must not erase a replacement session.
    static boolean withdraw(Context context,long expected) {
        if (expected<=0) return false;
        ColdReceive.cancel(expected,false);
        try {
            var saved=queueFor(context);
            saved.stopAuto(expected);
            if (saved.savedAuto()!=null) return false;
            // After process loss no service remains to cancel its Android signals.
            // New sessions also schedule on this same IO thread. A stale stop
            // cannot reach this point while a replacement grant exists.
            if (active==null) {
                try { scheduler(context,Connection.isPhone(context)).cancel(); }
                catch (RuntimeException ignored) { /* A leftover signal carries no grant. */ }
            }
            return true;
        } catch (Exception failure) { return false; }
    }

    static boolean withdrawIdle(Context context,long expected) {
        if (active!=null) return false;
        boolean done=withdraw(context,expected);
        if (active==null) publish(done?"OFF":"STOP_UNCONFIRMED");
        return done;
    }

    static SyncJobs scheduler(Context context,boolean phone) {
        return new SyncJobs(context,DirectJob.class,phone?ReceiveWindow.class:null,
            !phone && Build.VERSION.SDK_INT>=37?ReceiveWindow.class:null);
    }

    private void initialize(boolean automatic,long start,boolean redelivered,boolean remember,boolean reboot,
                            boolean restore,boolean personal) {
        if (!live()) return;
        try {
            if (!personal && !redelivered && !reboot && !Connection.ready(this,phone)) { shutdown("NO_BT"); return; }
            var identity=new Connection(this);
            ticket=identity.ticket();
            queue=queueFor(this);
            if (!queue.accepts(identity.scope())) { shutdown("BLOCKED"); return; }
            if (start>0) {
                int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                boolean valid=restore && !redelivered
                    ? queue.restoreAuto(start,boot,SystemClock.elapsedRealtime(),ticket)
                    : queue.startAuto(start,boot,SystemClock.elapsedRealtime(),ticket,redelivered,remember,reboot);
                if (!valid) {
                    shutdown("RESUME_DENIED"); return;
                }
                registeredStart=start;
            }
            jobs=scheduler(this,phone);
            plan=new RunPlan(SystemClock.elapsedRealtimeNanos(),phone,automatic);
            if (personal) {
                events=true;
                jobs.cancel();
                int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                queue.retireWindow(registeredStart,boot,SystemClock.elapsedRealtime(),ticket);
                // Subscribe before the first snapshot so inserts during recovery are not missed.
                if (!phone) subscription=SyncChanges.INSTANCE.observe(()->{
                    if (!Connection.IO.hasCallbacks(changedTail)) Connection.IO.post(changedTail);
                });
                listenForReturn();
                driveEvents(Signal.RESUME);
                return;
            }
            if (phone && registeredStart>0 && !(getApplicationContext() instanceof SyncJobs.FirstWindow) &&
                    !(getApplicationContext() instanceof QueueOwner)) ProcessLoss.mark(this,plan.generation);
            if ((redelivered || restore) && registeredStart>0) {
                int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                var saved=queue.savedWindow(registeredStart,boot,System.currentTimeMillis(),SystemClock.elapsedRealtime(),ticket);
                jobs.replaceDirect(registeredStart,plan.generation,saved,reboot);
            } else jobs.cancel();
            if (automatic && !phone) subscription=SyncChanges.INSTANCE.observe(()->Connection.IO.post(this::changed));
            if (!automatic) Connection.IO.postDelayed(manualLimit,65000);
            schedule();
        } catch (Exception failure) { shutdown("BLOCKED"); }
    }

    // Bluetooth is a timing hint only. Do not read addresses or use OS bonds as credentials.
    // The live round guard excludes connections made by our own radio.
    private void listenForReturn() {
        proximity=new BroadcastReceiver() {
            @Override public void onReceive(Context ctx,Intent event) {
                if (proximity!=this || !live()) return;
                if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(event.getAction())) {
                    int state=event.getIntExtra(BluetoothAdapter.EXTRA_STATE,-1);
                    if (state==BluetoothAdapter.STATE_ON) driveEvents(Signal.RESUME);
                    else if (state==BluetoothAdapter.STATE_OFF || state==BluetoothAdapter.STATE_TURNING_OFF) {
                        if (windowOpen) finish("BT_PAUSED");
                        else publish("BT_PAUSED");
                    }
                    return;
                }
                if (phone || windowOpen || !BluetoothDevice.ACTION_ACL_CONNECTED.equals(event.getAction())) return;
                int transport=event.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT,-1);
                if (transport!=BluetoothDevice.TRANSPORT_BREDR && transport!=BluetoothDevice.TRANSPORT_LE) return;
                driveEvents(Signal.RETURN);
            }
        };
        try {
            var filter=new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (!phone) filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            registerReceiver(proximity,filter,
                android.Manifest.permission.BLUETOOTH_PRIVILEGED,Connection.IO,Context.RECEIVER_EXPORTED);
        } catch (RuntimeException unavailable) { proximity=null; }
    }

    // Listen only while the watch has durable work. System events carry no identity or
    // authorization. The link looper rechecks the queue, battery, grant and pinned peer.
    static final class BacklogWake extends BroadcastReceiver {
        private final java.util.function.Consumer<Signal> retry;
        private Context owner;

        BacklogWake(java.util.function.Consumer<Signal> retry) { this.retry=retry; }

        boolean listen(Context context,Handler handler) {
            var filter=new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
            owner=context;
            try { context.registerReceiver(this,filter,null,handler,Context.RECEIVER_NOT_EXPORTED); }
            catch (RuntimeException unavailable) { owner=null; }
            return owner!=null;
        }

        @Override public void onReceive(Context context,Intent event) {
            if (owner==null) return;
            String action=event.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(action)) retry.accept(Signal.WAKE);
            else if (Intent.ACTION_USER_PRESENT.equals(action) || Intent.ACTION_POWER_CONNECTED.equals(action) ||
                    (PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action) &&
                     !owner.getSystemService(PowerManager.class).isDeviceIdleMode())) retry.accept(Signal.RETURN);
        }

        void close() {
            var registered=owner;
            owner=null;
            if (registered!=null) try { registered.unregisterReceiver(this); } catch (RuntimeException ignored) {}
        }
    }

    private void observeBacklog(boolean pending) {
        if (!pending) {
            if (backlogWake!=null) backlogWake.close();
            backlogWake=null;
        } else if (backlogWake==null) {
            backlogWake=new BacklogWake(this::driveEvents);
            if (!backlogWake.listen(this,Connection.IO)) backlogWake=null;
        }
    }

    // No scheduling, periodic wakeup or polling. Watch starts only with durable demand.
    private void driveEvents(Signal signal) {
        if (!live() || !events || windowOpen || powerPause!=null ||
                !plan.eligibleEvent(SystemClock.elapsedRealtime(),signal)) return;
        try {
            var state=phone?null:queue.status();
            if (state!=null) observeBacklog(state.getPending()>0);
            if (state!=null && state.getPending()==0) { publish("EMPTY"); return; }
            if (!Connection.allowed(this,phone)) { shutdown("NO_BT"); return; }
            var issue=EventPolicy.INSTANCE.powerIssue(batteryLevel());
            if (issue!=null) {
                var pause=new PowerPause(this::batteryLevel,this::charged);
                if (!pause.listen(this)) { shutdown(issue.name()); return; }
                powerPause=pause;
                publish("POWER_WAIT");
                return;
            }
            if (!Connection.ready(this,phone)) { publish("BT_PAUSED"); return; }
            if (!plan.demand(phone?0:state.getCommitted(),phone?0:state.getPending(),signal)) return;
            windowOpen=true;
            trigger=phone?"INCOMING":"QUEUE";
            phase="START";
            var identity=new Connection(this);
            if (!authorized(identity)) { shutdown("RESUME_DENIED"); return; }
            if (phone) {
                publish("STARTING");
                radio=Radio.listen(this,Connection.IO.getLooper(),identity,Connection.SYNC,this,()->{
                    if (!authorized(identity)) throw new IllegalStateException();
                    if (EventPolicy.INSTANCE.powerIssue(batteryLevel())!=null) return null;
                    return eventPipe(identity);
                });
                // Bound only registration. No timer runs while waiting for the first frame.
                if (!Connection.IO.postDelayed(timeout,15000L)) { shutdown("FAILED"); return; }
                radio.start();
            } else {
                var pipe=eventPipe(identity);
                radio=new Radio(this,Connection.IO.getLooper(),identity,pipe,Connection.SYNC,false,false,true,this);
                publish("RUNNING");
                radio.startWithRouteCheck();
            }
        } catch (Exception failure) { shutdown("FAILED"); }
    }

    private boolean authorized(Connection identity) throws Exception {
        int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
        return live() && windowOpen && registeredStart>0 && Connection.allowed(this,phone) &&
            identity.matches(ticket) && queue.permitsAuto(registeredStart,boot,SystemClock.elapsedRealtime(),ticket) &&
            queue.accepts(identity.scope());
    }

    private local.health.link.SecurePipe eventPipe(Connection identity) throws Exception {
        Connection.IO.removeCallbacks(timeout);
        admission=plan.open(SystemClock::elapsedRealtime,this::live);
        if (!phone && getSystemService(BatteryManager.class).isCharging()) observeExternalPower();
        var pipe=identity.stream(queue,admission);
        if (!admission.allowed() || !Connection.IO.postDelayed(timeout,admission.remainingMs())) {
            pipe.close();
            throw new IllegalStateException();
        }
        return pipe;
    }

    private void changed() {
        if (!live()) return;
        if (opportunity("QUEUE")) return;
        try {
            schedule();
        } catch (Exception failure) { shutdown("FAILED"); }
    }

    private boolean opportunity(String source) {
        if (!live() || plan==null || timing==null) return false;
        int round=plan.waitingAutomatic();
        if (round==0) return false;
        long now=SystemClock.elapsedRealtime();
        long due=timing.getDue();
        var state=SyncSchedule.onWake(System.currentTimeMillis(),now,timing.getTarget(),due,!phone);
        if (state==SyncSchedule.Timing.EARLY) return false;
        if (state!=SyncSchedule.Timing.READY) {
            // Claim before cancellation so queued alarm/job callbacks cannot reopen this round.
            if (!plan.begin(plan.generation,round)) return false;
            cancelAlarm();
            try { jobs.cancelWindow(round); }
            catch (RuntimeException failure) { shutdown("FAILED"); return true; }
            trigger=source+"_"+state.name();
            attemptInfo="NONE";
            discoveryInfo="NONE_NONE";
            intervals="";
            routeInfo="";
            delays="NA/"+RunPlan.lag(now,due);
            advance("EXPIRED");
            return true;
        }
        if ("CLOCK".equals(source) || plan.opportunity(now,due)!=round) return false;
        claimSignal(plan.generation,round,source);
        return true;
    }

    private void wakeOpportunities(int round,long due) {
        // One non-waking deadline on either side. Uptime stops during suspend.
        awakeDeadline=()->{
            if (live() && plan.waiting(plan.generation,round)) opportunity("AWAKE");
        };
        Connection.IO.postDelayed(awakeDeadline,Math.max(0,due-SystemClock.elapsedRealtime()));
        var actions=new IntentFilter(Intent.ACTION_SCREEN_ON);
        actions.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        actions.addAction(Intent.ACTION_POWER_CONNECTED);
        actions.addAction(Intent.ACTION_TIME_CHANGED);
        wakeEvents=new BroadcastReceiver() {
            @Override public void onReceive(Context ctx,Intent event) {
                if (!live() || wakeEvents!=this || !plan.waiting(plan.generation,round)) return;
                String action=event.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action)) opportunity("SCREEN");
                else if (Intent.ACTION_POWER_CONNECTED.equals(action)) opportunity("POWER");
                else if (Intent.ACTION_TIME_CHANGED.equals(action)) opportunity("CLOCK");
                else if (PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action) &&
                        !getSystemService(PowerManager.class).isDeviceIdleMode()) opportunity("RESUME");
            }
        };
        try { registerReceiver(wakeEvents,actions,null,Connection.IO,Context.RECEIVER_NOT_EXPORTED); }
        catch (RuntimeException unavailable) { wakeEvents=null; }
    }

    private int batteryLevel() {
        try {
            return getSystemService(BatteryManager.class).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (RuntimeException unavailable) { return Integer.MIN_VALUE; }
    }

    // One subscription per pause on the link looper. A broadcast is only a hint to
    // recheck capacity. Its contents cannot authorize a window or supply a level.
    static final class PowerPause extends BroadcastReceiver {
        private final java.util.function.IntSupplier level;
        private final Runnable resume;
        private Context owner;
        private boolean used;

        PowerPause(java.util.function.IntSupplier level,Runnable resume) {
            this.level=level;
            this.resume=resume;
        }

        boolean listen(Context context) {
            if (used) return false;
            used=true;
            owner=context;
            try {
                context.registerReceiver(this,new IntentFilter(Intent.ACTION_BATTERY_CHANGED),null,
                    Connection.IO,Context.RECEIVER_NOT_EXPORTED);
                return true;
            } catch (RuntimeException failure) {
                close();
                return false;
            }
        }

        @Override public void onReceive(Context context,Intent event) {
            if (owner==null || !Intent.ACTION_BATTERY_CHANGED.equals(event.getAction()) ||
                EventPolicy.INSTANCE.powerIssue(level.getAsInt())!=null) return;
            close();
            resume.run();
        }

        void close() {
            var registered=owner;
            owner=null;
            if (registered!=null) try { registered.unregisterReceiver(this); } catch (RuntimeException ignored) {}
        }
    }

    private void charged() {
        powerPause=null;
        if (!live()) return;
        if (events) { driveEvents(Signal.RESUME); return; }
        if (!Connection.allowed(this,phone)) { shutdown("NO_BT"); return; }
        try { schedule(); } catch (Exception failure) { shutdown("FAILED"); }
    }

    private void schedule() throws Exception {
        if (events) throw new IllegalStateException();
        // A scheduled window will inspect the current queue. Avoid a COUNT for each added row.
        if (!live() || powerPause!=null || !plan.canSchedule()) return;
        long pending=phone?0:queue.status().getPending();
        if (plan.automatic && (phone || pending>0) && EventPolicy.INSTANCE.powerIssue(batteryLevel())==Decision.LOW_POWER) {
            var pause=new PowerPause(this::batteryLevel,this::charged);
            if (pause.listen(this)) {
                powerPause=pause;
                timing=null;
                publish("POWER_WAIT");
                return;
            }
            // If Android refused the subscription, keep the ordinary slot.
            // Admission still requires a valid capacity above the threshold.
        }
        int round=plan.request(pending);
        if (round==0) {
            if (!phone && pending==0 && current==null) {
                if (!plan.automatic) shutdown("EMPTY"); else publish("EMPTY");
            }
            return;
        }
        if (plan.automatic) {
            timing=jobs.scheduleDirect(plan.generation,round);
            if (registeredStart>0 && timing.getRegular()) {
                int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                if (!queue.rememberWindow(registeredStart,boot,System.currentTimeMillis(),
                        SystemClock.elapsedRealtime(),ticket,timing)) {
                    shutdown("RESUME_DENIED"); return;
                }
            }
            if (registeredStart>0 && timing.getDue()<=SystemClock.elapsedRealtime() &&
                    (timing.getRegular() || getApplicationContext() instanceof SyncJobs.RetryWindow) &&
                    opportunity("AWAKE")) return;
            arm(round);
            publish(plan.scheduledStatus(timing.getSlot()));
        } else if (plan.begin(plan.generation,round)) {
            // The one-shot foreground service is already running on its serialized IO thread.
            // Keep the same admission and radio limits, with no second process or expedited job.
            openWindow(System.currentTimeMillis(),SystemClock.elapsedRealtime(),false,"MANUAL");
        }
    }

    // Link IO thread only. Detach the in-process wake sources without cancelling the job.
    void cancelAlarm() {
        if (awakeDeadline!=null) Connection.IO.removeCallbacks(awakeDeadline);
        awakeDeadline=null;
        if (wakeEvents!=null) {
            try { unregisterReceiver(wakeEvents); } catch (RuntimeException ignored) {}
            wakeEvents=null;
        }
        if (alarm==null) return;
        try { getSystemService(AlarmManager.class).cancel(alarm); } catch (RuntimeException ignored) {}
        alarm=null;
    }

    private void arm(int round) {
        cancelAlarm();
        long due=timing.getDue();
        if (due>=0) wakeOpportunities(round,due);
        if (due<0 || Build.VERSION.SDK_INT<34) return;
        final AlarmManager alarms;
        try { alarms=getSystemService(AlarmManager.class); }
        catch (RuntimeException unavailable) { return; }
        if (alarms==null) return;
        alarm=()->{
            if (!live() || !plan.waiting(plan.generation,round)) return;
            if (plan.directListener(Build.VERSION.SDK_INT)) {
                claimSignal(plan.generation,round,"LISTENER");
                return;
            }
            try { jobs.signalListener(plan.generation,round); } catch (RuntimeException ignored) {}
        };
        // Same public listener APIs as the bench. No exact alarm permission.
        if (Build.VERSION.SDK_INT>=37) {
            try {
                AlarmManager.class.getMethod("setExactAndAllowWhileIdle",int.class,long.class,String.class,
                    Executor.class,AlarmManager.OnAlarmListener.class).invoke(alarms,
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,due,"local-sync",
                    (Executor)command->{
                        long entry=SystemClock.elapsedRealtime();
                        Connection.IO.post(()->{
                            dispatch=entry;
                            try { command.run(); } finally { dispatch=-1; }
                        });
                    },alarm);
                return;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        try { alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,due,"local-sync",alarm,Connection.IO); }
        catch (RuntimeException ignored) { /* JobScheduler remains responsible for the window. */ }
    }

    void signal(Intent intent) {
        if (plan!=null && plan.directListener(Build.VERSION.SDK_INT))
            claimSignal(intent.getLongExtra("base",-1),intent.getIntExtra("round",0),"ALARM");
    }

    // Called on the same IO thread as begin(). Only a running foreground session has authority.
    // The alarm supplies no timing or payload. Use the original local deadlines.
    private void claimSignal(long generation,int round,String source) {
        if (!live() || plan==null || !plan.automatic || timing==null ||
                SystemClock.elapsedRealtime()<timing.getDue() || !plan.begin(generation,round)) return;
        try {
            var power=getSystemService(PowerManager.class);
            boolean interactive=power.isInteractive();
            if (plan.offerJob(interactive)) {
                // Keep the original job while interactive. A screen can go dark mid-discovery.
                jobs.cancelWindowSignal(round);
                if (RunPlan.expedite(interactive,power.isDeviceIdleMode())) {
                    try { plan.promoted(jobs.signalListener(generation,round)); }
                    catch (RuntimeException unavailable) { /* The listener still owns the window. */ }
                }
            } else jobs.cancelWindow(round);
        }
        catch (RuntimeException failure) { shutdown("FAILED"); return; }
        openWindow(timing.getTarget(),timing.getDue(),!phone,source);
    }

    void begin(DirectJob.Task task) {
        JobParameters params=task.params;
        PersistableBundle args=params.getExtras();
        if (live() && windowOpen && current==null && plan!=null && args.getInt("part")==SyncJobs.PART &&
                plan.attachJob(args.getLong("base",-1),args.getInt("round",0),args.getBoolean("signal",false))) {
            current=task;
            trigger+="_JOB";
            if (!task.live()) interrupted(task);
            return;
        }
        if (!live() || plan==null || args.getInt("part")!=SyncJobs.PART ||
                !plan.begin(args.getLong("base",-1),args.getInt("round",0))) {
            task.finish();
            return;
        }
        current=task;
        try { jobs.cancelWindowSignal(args.getInt("round",0)); }
        catch (RuntimeException failure) { shutdown("FAILED"); return; }
        if (!task.live()) { interrupted(task); return; }
        openWindow(args.getLong("target",-1),args.getLong("due",-1),args.getBoolean("longWatch",false),
            args.getBoolean("listener",false)?"PROMOTED":"JOB");
    }

    private void openWindow(long target,long due,boolean longWatch,String source) {
        trigger=source;
        attemptInfo="NONE";
        discoveryInfo="NONE_NONE";
        intervals="";
        routeInfo="";
        windowOpen=true;
        cancelAlarm();
        try {
            long now=SystemClock.elapsedRealtime();
            delays=RunPlan.lag("LISTENER".equals(source)?dispatch:-1,due)+"/"+RunPlan.lag(now,due);
            var decisionTime=SyncSchedule.timing(System.currentTimeMillis(),now,target,due,longWatch);
            if (decisionTime!=SyncSchedule.Timing.READY) {
                trigger=source+"_"+decisionTime.name();
                finish("EXPIRED"); return;
            }
            admission=plan.open(SystemClock::elapsedRealtime,()->live() && (current==null || current.live()));
            if (!admission.allowed()) { finish("EXPIRED"); return; }
            if (!Connection.allowed(this,phone)) { finish("NO_BT"); return; }
            Connection identity=new Connection(this);
            if (!identity.matches(ticket)) { finish("BLOCKED"); return; }
            if (plan.automatic && registeredStart>0) {
                int boot=Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1);
                boolean admitted="NEARBY".equals(source)
                    ? timing==null && plan.isNearby() && queue.permitsAuto(registeredStart,boot,SystemClock.elapsedRealtime(),ticket)
                    : timing!=null && timing.getDue()==due && timing.getTarget()==target &&
                    longWatch==!phone && (timing.getRegular()
                    ? queue.claimWindow(registeredStart,boot,System.currentTimeMillis(),SystemClock.elapsedRealtime(),ticket,timing)
                    : getApplicationContext() instanceof SyncJobs.FirstWindow &&
                      queue.permitsAuto(registeredStart,boot,SystemClock.elapsedRealtime(),ticket));
                if (!admitted) {
                    finish("RESUME_DENIED"); return;
                }
            }
            int level=batteryLevel();
            var powerIssue=EventPolicy.INSTANCE.powerIssue(level);
            if (powerIssue!=null) { finish(powerIssue.name()); return; }
            if (!Connection.ready(this,phone)) { finish(plan.automatic?"BT_PAUSED":"NO_BT"); return; }
            if (!phone) {
                var power=new PowerState(level,getSystemService(BatteryManager.class).isCharging(),
                    Settings.Global.getInt(getContentResolver(),Settings.Global.BOOT_COUNT,-1),SystemClock.elapsedRealtime());
                if (registeredStart>0 && plan.automatic && power.getCharging()) observeExternalPower();
                String scope=identity.scope();
                if (!admission.allowed()) { finish("EXPIRED"); return; }
                var decision=queue.reserve(scope,Opportunity.READY,power,true);
                if (decision!=Decision.SEND) { finish(decision.name()); return; }
            }
            if (!admission.allowed()) { finish("EXPIRED"); return; }
            var pipe=identity.stream(queue,admission);
            if (!live() || !identity.matches(ticket)) { shutdown("BLOCKED"); return; }
            long remaining=admission.remainingMs();
            if (remaining==0) { finish("EXPIRED"); return; }
            phase="START";
            publish("RUNNING");
            radio=new Radio(this,Connection.IO.getLooper(),identity,pipe,Connection.SYNC,phone,false,true,this);
            if (!Connection.IO.postDelayed(timeout,remaining)) { finish("EXPIRED"); return; }
            if (plan.checkServiceRoute()) radio.startWithRouteCheck();
            else radio.start();
        } catch (Exception failure) { finish("FAILED"); }
    }

    @Override public void stage(String next) {
        var prior=phase;
        phase=next;
        if (events && phone && "READY".equals(next)) {
            Connection.IO.removeCallbacks(timeout);
            publish("LISTENING");
            return;
        }
        if (events && phone && "TLS".equals(next)) publish("RUNNING");
        if (!BuildConfig.DEBUG) return;
        var round=status;
        if (!"RUNNING".equals(round.state()) || RunPlan.Status.progress(phone,prior).equals(RunPlan.Status.progress(phone,next)))
            return;
        // Keep job observers and history refreshes out of intermediate radio phases.
        Connection.MAIN.post(()->{
            if (active==this && !closing && status==round)
                SyncIndicator.INSTANCE.publish(progress());
        });
    }

    private JobParameters endWindow() {
        windowOpen=false;
        if (powerRemoved!=null) {
            try { unregisterReceiver(powerRemoved); } catch (RuntimeException ignored) {}
            powerRemoved=null;
        }
        if (admission!=null) admission.close();
        admission=null;
        Connection.IO.removeCallbacks(timeout);
        if (radio!=null) {
            attemptInfo=radio.attemptInfo();
            discoveryInfo=radio.discoveryInfo();
            if (getApplicationContext() instanceof QueueOwner) {
                routeInfo=radio.routeInfo();
                if (!phone) intervals="_MS_"+radio.intervals()+"_RX_"+radio.receptionInfo();
            }
            if (radio.reconnects()>0) trigger+="_RETRY";
            radio.close();
        }
        radio=null;
        var stop=current==null?null:current.finish();
        int pending=plan==null?0:plan.takeOffer();
        if (pending!=0) {
            try { jobs.cancelWindow(pending); } catch (RuntimeException ignored) {}
        }
        current=null;
        return stop;
    }

    void interrupted(DirectJob.Task task) {
        if (task!=current || task.live()) return;
        advance(interruption(java.util.Objects.requireNonNull(endWindow())));
    }

    private String interruption(JobParameters params) {
        int reason=params.getStopReason();
        boolean temporary=reason==JobParameters.STOP_REASON_PREEMPT || reason==JobParameters.STOP_REASON_QUOTA
                || reason==JobParameters.STOP_REASON_DEVICE_STATE || reason==JobParameters.STOP_REASON_TIMEOUT
                || reason==JobParameters.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW;
        return plan.automatic && temporary?"JOB_DEFERRED":"INTERRUPTED";
    }

    @Override public void finish(String result) {
        if (!windowOpen) return;
        var stop=endWindow();
        advance(stop==null?result:interruption(stop));
    }

    private void advance(String result) {
        if (events) {
            // A remote handshake failure closes only that transport, never the owner's grant.
            boolean rejected=phone && switch(result) {
                case "PIN_REJECTED","NO_CERT","TLS_REJECTED","HANDSHAKE_FAILED" -> true;
                default -> false;
            };
            if ("NO_BT".equals(result) && Connection.allowed(this,phone)) result="BT_PAUSED";
            if (!live() || !plan.finishEvent(rejected?"LOST_TLS":result,SystemClock.elapsedRealtime())) {
                shutdown(result); return;
            }
            boolean resume=phone || "EVENT_ACK".equals(result);
            if (!phone && !resume) publish("WAIT_LINK");
            // Re-read the tail, including commits that raced the last receipt.
            Connection.IO.removeCallbacks(changedTail);
            Connection.IO.post(()->driveEvents(resume?Signal.RESUME:Signal.INSERT));
            return;
        }
        if (!live() || !plan.finish(result)) { shutdown(result); return; }
        try { schedule(); } catch (Exception failure) { shutdown("SCHEDULE_FAILED"); }
    }

    private void shutdown(String result) {
        if (closed) return;
        closed=closing=true;
        Connection.IO.removeCallbacks(manualLimit);
        Connection.IO.removeCallbacks(changedTail);
        observeBacklog(false);
        if (proximity!=null) {
            try { unregisterReceiver(proximity); } catch (RuntimeException ignored) {}
            proximity=null;
        }
        if (plan!=null) plan.close();
        if (powerPause!=null) powerPause.close();
        powerPause=null;
        cancelAlarm();
        endWindow();
        if (subscription!=null) try { subscription.close(); } catch (Exception ignored) {}
        if (jobs!=null) try { jobs.cancel(); } catch (RuntimeException ignored) {}
        long cancel=stopRequested?requestedStart:registeredStart;
        if (stopRequested) result="OFF";
        if (cancel>0 && !withdraw(this,cancel)) result="STOP_UNCONFIRMED";
        if (ticket!=null) Arrays.fill(ticket,(byte)0);
        if (active==this) {
            publish(result);
            stopSelf();
        }
    }

    @Override public void onDestroy() {
        closing=true;
        Connection.IO.post(()->{
            shutdown("OFF");
            if (active==this) active=null;
        });
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
