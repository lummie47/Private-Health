package local.health.direct;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.util.Date;
import local.health.link.PairKeys;
import local.health.storage.SyncChanges;
import local.health.storage.SyncIndicator;
import local.health.storage.SyncStatus;
import local.health.storage.SavedAuto;
import local.health.storage.Vault;

/** Private, explicit UI. No external actions, pairing extras, or saved secrets. */
@android.annotation.SuppressLint("SetTextI18n")
public final class LinkActivity extends Activity implements Enrollment.Screen {
    private static final int NEARBY=51;
    private boolean denied;
    private LinkPanel panel;
    private ScrollView scroll;
    private boolean phone,visible,confirmRevoke,busy;
    private long savedStart;
    private int generation;
    private Enrollment pairing;
    private String notice="";
    private AutoCloseable subscription;
    private AutoCloseable progressSubscription;
    private boolean starting;
    private final Runnable update=()->{ starting=false; refresh(); };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        try { phone=Connection.isPhone(this); } catch (RuntimeException wrongDevice) { finish(); return; }
        panel=new LinkPanel(this,phone);
        scroll=panel.scroll;
        if (phone) {
            scroll.setOnApplyWindowInsetsListener((view,insets)->{
                var padding=insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(padding.left,padding.top,padding.right,padding.bottom);
                return insets;
            });
        }
        // The phone window may not have a decor view until content is installed.
        setContentView(scroll);
        if (phone) {
            int bars=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            var controller=getWindow().getInsetsController();
            if (controller!=null) controller.setSystemBarsAppearance(panel.light?bars:0,bars);
        }
    }

    private void stopRotary() {
        if (panel!=null) panel.stopRotary();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        if (!focused && panel!=null) panel.pauseInput();
        super.onWindowFocusChanged(focused);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (visible && hasWindowFocus() && panel!=null && panel.rotary(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }
    private void note(String value) { panel.note(value); }
    private void title(String value) { panel.title(value); }
    private void button(String value,int color,Runnable click) {
        panel.button(value,color,()->{ if (visible && hasWindowFocus() && !busy) click.run(); });
    }

    @Override protected void onResume() {
        super.onResume();
        visible=true;
        DirectService.observer=update;
        if (BuildConfig.DEBUG) subscription=SyncChanges.INSTANCE.observe(()->Connection.MAIN.post(this::refresh));
        if (BuildConfig.DEBUG) progressSubscription=SyncIndicator.INSTANCE.observe(()->{
            if (visible && !busy && !confirmRevoke && pairing==null && DirectService.running() &&
                "RUNNING".equals(DirectService.status.state())) panel.updateProgress(DirectService.progress());
        });
        refresh();
    }
    @Override protected void onPause() {
        if (panel!=null) panel.pauseInput();
        visible=false;
        starting=false;
        generation++;
        if (DirectService.observer==update) DirectService.observer=null;
        if (subscription!=null) try { subscription.close(); } catch (Exception ignored) {}
        if (progressSubscription!=null) try { progressSubscription.close(); } catch (Exception ignored) {}
        cancelPairing();
        if (panel!=null) {
            if (confirmRevoke) panel.clear();
            else panel.invalidateActions();
        }
        confirmRevoke=false;
        super.onPause();
    }

    private void refresh() {
        if (!visible || starting || pairing!=null || busy || confirmRevoke) return;
        int n=++generation;
        Connection.IO.post(()->{
            try {
                Connection identity=new Connection(this);
                PairKeys.State state=identity.state();
                var queue=Vault.Companion.open(this).getSync();
                SyncStatus sync=BuildConfig.DEBUG?queue.status():null;
                var saved=queue.savedAuto();
                Connection.MAIN.post(()->{
                    if (visible && n==generation) render(state,sync,saved);
                });
            } catch (Exception failure) {
                Connection.MAIN.post(()->{
                    if (visible && n==generation) {
                        panel.clear();
                        title("Доступ закрыт");
                        note("Не удалось открыть настройки безопасности. Записи сохранены.");
                        if (DirectService.running()) button("Остановить",panel.warning,DirectService::stop);
                        button("Повторить",panel.ink,this::refresh);
                    }
                });
            }
        });
    }

    private String exchange(RunPlan.Status state,boolean running,boolean savedIdle) {
        if (running && "RUNNING".equals(state.state())) return DirectService.progress();
        if (!running && "SCHEDULED".equals(state.state())) return LinkPanel.status("OFF",false,savedIdle);
        if (!"SCHEDULED".equals(state.state())) return LinkPanel.status(state.state(),running,savedIdle);
        Date next=new Date(state.slot());
        String time=android.text.format.DateFormat.getTimeFormat(this).format(next);
        if (!android.text.format.DateUtils.isToday(state.slot()))
            time=android.text.format.DateFormat.getDateFormat(this).format(next)+" "+time;
        return LinkPanel.planned(state,time);
    }

    private void render(PairKeys.State state,SyncStatus sync,SavedAuto saved) {
        savedStart=saved==null?0:saved.getStart();
        String trust=switch(state) {
            case ACTIVE -> "Доверенная пара";
            case PENDING -> "Сверка не завершена";
            case REVOKED -> "Доверие отозвано";
            case EMPTY -> "Нет привязки";
        };
        String last=null;
        if (BuildConfig.DEBUG) {
            Long confirmed=sync.getConfirmed();
            if ((confirmed!=null || sync.getCommitted()!=0) && local.health.model.ReceiptTime.INSTANCE.format(
                    confirmed,sync.getCommitted(),System.currentTimeMillis(),java.time.ZoneId.systemDefault())==null) {
                last="Время неизвестно";
            } else if (confirmed!=null) {
                var date=new Date(confirmed);
                String day=android.text.format.DateUtils.isToday(confirmed)?"Сегодня":
                    android.text.format.DateFormat.getDateFormat(this).format(date);
                last=day+" · "+android.text.format.DateFormat.getTimeFormat(this).format(date);
            }
        }
        var current=DirectService.status;
        boolean running=DirectService.running();
        boolean allowed=Connection.allowed(this,phone);
        if (allowed) denied=false;
        boolean savedIdle=saved!=null && !saved.getCleanupRequired() && !running;
        String previous=BuildConfig.DEBUG && running?current.panelReason():"";
        String message=denied && !running && (saved==null || savedIdle && state==PairKeys.State.ACTIVE) ?
            "Если запрос не появляется, проверьте доступ к устройствам поблизости в разрешениях приложения." : notice;
        panel.show(new LinkPanel.State(trust,state==PairKeys.State.ACTIVE,state==PairKeys.State.PENDING,
            allowed,running,getResources().getBoolean(R.bool.direct_boot_available),
            BuildConfig.DEBUG?exchange(current,running,savedIdle):"",previous,last,sync,message,saved!=null,saved!=null && saved.getAfterUnlock(),
            saved!=null && saved.getCleanupRequired()),this::perform);
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code!=NEARBY) return;
        // A permission callback must never replay a previous action or start a session.
        denied=!Connection.allowed(this,phone);
        refresh();
    }

    private void perform(LinkPanel.Action command) {
        if (!visible || !hasWindowFocus() || busy || pairing!=null || confirmRevoke) return;
        if (!BuildConfig.DEBUG &&
                (command==LinkPanel.Action.ONCE || command==LinkPanel.Action.AUTO)) return;
        switch(command) {
            case BACK -> finish();
            case ALLOW -> {
                notice="";
                panel.invalidateActions();
                try { requestPermissions(Connection.permissions(phone),NEARBY); }
                catch (RuntimeException unavailable) { denied=true; refresh(); }
            }
            case PAIR -> pair();
            case ONCE -> start(false);
            case AUTO -> start(true);
            case RESUME -> start(true,true);
            case STOP -> {
                if (DirectService.active==null && savedStart>0) withdraw();
                else DirectService.stop();
            }
            case WITHDRAW -> withdraw();
            case REVOKE -> askRevoke();
        }
    }

    private void withdraw() {
        if (savedStart<=0 || DirectService.active!=null) { refresh(); return; }
        long expected=savedStart;
        ColdReceive.cancel(expected,false);
        generation++;
        busy=true;
        Connection.IO.post(()->{
            boolean ok=DirectService.withdrawIdle(this,expected);
            Connection.MAIN.post(()->{
                busy=false;
                notice=ok?"Доступ приостановлен. Записи сохранены.":"Не удалось подтвердить отмену. Повторите проверку.";
                refresh();
            });
        });
    }

    private void start(boolean automatic) {
        start(automatic,false);
    }

    private void start(boolean automatic,boolean remember) {
        if (starting || DirectService.active!=null || ColdReceive.busy()) { refresh(); return; }
        int launch=++generation;
        starting=true;
        panel.starting(automatic);
        notice="";
        try {
            Intent service=new Intent(this,DirectService.class).setAction(automatic?DirectService.AUTO:DirectService.ONCE);
            if (automatic) service.putExtra(DirectService.STARTED,android.os.SystemClock.elapsedRealtimeNanos());
            if (remember) service.putExtra(DirectService.AFTER_UNLOCK,true);
            if (startForegroundService(service)==null) throw new IllegalStateException();
            // Only refresh the UI if Android never reports a state. Never retry a user action.
            Connection.MAIN.postDelayed(()->{
                if (visible && starting && launch==generation) update.run();
            },5000);
        } catch (RuntimeException failure) {
            starting=false;
            notice="Не удалось разрешить доступ. Проверьте разрешения.";
            refresh();
        }
    }

    private void askRevoke() {
        stopRotary();
        generation++;
        confirmRevoke=true;
        panel.clear();
        scroll.scrollTo(0,0);
        panel.revokePrompt(()->{
            if (!visible || !hasWindowFocus() || busy || !confirmRevoke) return;
            panel.invalidateActions();
            busy=true;
            long expected=savedStart;
            DirectService.stop();
            Connection.IO.post(()->{
                boolean cleared=expected<=0 || DirectService.withdraw(this,expected);
                boolean ok;
                try { new Connection(this).revoke(); ok=true; } catch (Exception failure) { ok=false; }
                String result=(ok?"Доверие отозвано.":"Не удалось отозвать доверие.")+
                    (cleared?"":" Проверьте отмену автозапуска.");
                Connection.MAIN.post(()->{ busy=confirmRevoke=false; notice=result; refresh(); });
            });
        },()->{
            if (!visible || !hasWindowFocus() || busy || !confirmRevoke) return;
            confirmRevoke=false; panel.clear(); refresh();
        });
    }

    private void pair() {
        if (DirectService.active!=null || ColdReceive.busy() || pairing!=null) return;
        generation++;
        notice="";
        pairing=new Enrollment(this,this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!show(pairing,null) || !pairing.begin()) {
            notice="Другая сверка или передача уже идёт.";
            cancelPairing();
        }
    }

    @Override public void progress(Enrollment source,String phase) {
        if (visible && pairing==source && !isFinishing() && !isDestroyed()) panel.findingStage(phase);
    }

    @Override public boolean show(Enrollment source,String code) {
        if (!visible || pairing!=source || isFinishing() || isDestroyed()) return false;
        if (code==null) {
            panel.finding(()->{
                if (visible && hasWindowFocus() && pairing==source) cancelPairing();
            });
            return true;
        } else {
            scroll.scrollTo(0,0);
            return panel.comparison(code,()->{
                if (!visible || !hasWindowFocus() || busy || pairing!=source) return;
                panel.clear();
                title("Ждём подтверждение");
                button("Отмена",panel.warning,this::cancelPairing);
                source.approve();
            },()->{
                if (visible && hasWindowFocus() && !busy && pairing==source) cancelPairing();
            });
        }
    }

    private void cancelPairing() {
        if (pairing==null) return;
        pairing.cancel();
        pairing=null;
        panel.clear();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        refresh();
    }

    @Override public void ended(Enrollment source,String outcome) {
        if (source!=pairing) return;
        pairing=null;
        panel.clear();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        notice=switch(outcome) {
            case "PAIRED" -> "Код подтверждён обеими сторонами.";
            case "PIN_REJECTED" -> "Устройство не распознано. Доступ закрыт.";
            case "NO_BT" -> "Bluetooth недоступен. Проверьте разрешения.";
            default -> "Сверка не завершена. Проверьте состояние на обоих устройствах.";
        };
        if ("PAIRED".equals(outcome) && visible && !isFinishing() && !isDestroyed() &&
                !BuildConfig.DEBUG) {
            start(true,true);
            return;
        }
        refresh();
    }
}
