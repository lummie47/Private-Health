package local.health.direct;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;
import local.health.storage.SyncStatus;

/** Presentation only. No permissions, keys, queue or service access. */
@android.annotation.SuppressLint("SetTextI18n")
final class LinkPanel {
    enum Action { BACK,ALLOW,PAIR,ONCE,AUTO,RESUME,STOP,WITHDRAW,REVOKE }
    record State(String trust,boolean active,boolean pending,boolean allowed,boolean running,
                 boolean bootOption,String exchange,String previousCode,String confirmed,
                 SyncStatus sync,String notice,boolean saved,boolean afterUnlock,boolean cleanupRequired) {
        @Override public String toString() { return "State(redacted)"; }
    }
    private final Context context;
    private Object revision=new Object();

    // A framework click may already be queued when the activity pauses or a
    // different confirmation replaces the current controls.
    private TextView liveHeadline,findingTitle;
    void invalidateActions() { revision=new Object(); liveHeadline=findingTitle=null; }
    void updateProgress(String value) {
        if (liveHeadline!=null && !value.contentEquals(liveHeadline.getText())) liveHeadline.setText(value);
    }
    void clear() {
        stopRotary();
        invalidateActions();
        body.removeAllViews();
    }
    private final boolean phone;
    final boolean light;
    final int ink,muted,accent,amber,warning,background,surface,onAccent;
    final LinearLayout body;
    final ScrollView scroll;
    private final RotaryMotion motion=new RotaryMotion();
    private final Runnable frame=this::drawRotary;
    private boolean posted,tracking;

    void stopRotary() {
        if (posted) scroll.removeCallbacks(frame);
        posted=false;
        motion.stop();
    }

    void pauseInput() {
        stopRotary();
        tracking=false;
    }

    private int end() { return Math.max(0,body.getHeight()-scroll.getHeight()); }

    private static float scale() {
        return ValueAnimator.areAnimatorsEnabled()?ValueAnimator.getDurationScale():0;
    }

    private void requestFrame() {
        if (!posted && motion.moving() && scroll.isAttachedToWindow()) {
            posted=true;
            scroll.postOnAnimation(frame);
        }
    }

    private void drawRotary() {
        posted=false;
        if (!scroll.isAttachedToWindow() || !scroll.hasWindowFocus()) { stopRotary(); return; }
        advanceRotary(AnimationUtils.currentAnimationTimeMillis(),scale());
        requestFrame();
    }

    void advanceRotary(long now,float durationScale) {
        if (motion.moving()) scroll.scrollTo(0,motion.step(now,scroll.getScrollY(),end(),durationScale));
    }

    boolean rotary(MotionEvent event) {
        if (phone || event.getAction()!=MotionEvent.ACTION_SCROLL ||
                !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) return false;
        if (tracking) return true;
        long now=AnimationUtils.currentAnimationTimeMillis();
        double delta=-event.getAxisValue(MotionEvent.AXIS_SCROLL)*
            ViewConfiguration.get(context).getScaledVerticalScrollFactor();
        motion.turn(now,scroll.getScrollY(),end(),delta);
        if (scale()==0) advanceRotary(now,0);
        requestFrame();
        return true;
    }

    LinkPanel(Context context,boolean phone) {
        this.context=context;
        this.phone=phone;
        light=phone && (context.getResources().getConfiguration().uiMode &
            Configuration.UI_MODE_NIGHT_MASK)!=Configuration.UI_MODE_NIGHT_YES;
        ink=light?0xFF171B2A:0xFFF4F4FA;
        muted=light?0xFF565C70:0xFFB7BFCB;
        accent=light?0xFF006B5A:0xFF98E7D1;
        amber=light?0xFF874707:0xFFFFBC81;
        warning=light?0xFFAA322B:0xFFFFAD9D;
        background=light?0xFFF2F4F8:0xFF000000;
        surface=light?0xFFFFFFFF:0xFF181B22;
        onAccent=light?0xFFFFFFFF:0xFF05352E;
        scroll=new ScrollView(context) {
            private final local.health.round.RoundScroll edge=phone?null:
                new local.health.round.RoundScroll(context.getResources().getDisplayMetrics().density);
            @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
                super.dispatchDraw(canvas);
                if (edge==null) return;
                int y=getScrollY(),range=end();
                if (range<=0) return;
                int saved=canvas.save();
                canvas.translate(0,y);
                edge.draw(canvas,getWidth(),getHeight(),y>0,y<range,(float)y/range);
                canvas.restoreToCount(saved);
            }
            @Override protected void onDetachedFromWindow() {
                pauseInput();
                super.onDetachedFromWindow();
            }
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                int action=event.getActionMasked();
                boolean covered=(event.getFlags() & (MotionEvent.FLAG_WINDOW_IS_OBSCURED |
                    MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED))!=0;
                if (action==MotionEvent.ACTION_DOWN || covered) stopRotary();
                if (covered) {
                    if (tracking) {
                        // Send an unflagged cancellation, never forward coordinates of
                        // an obscured touch to a control or let a later UP click it.
                        tracking=false;
                        var cancel=MotionEvent.obtain(event.getDownTime(),event.getEventTime(),
                            MotionEvent.ACTION_CANCEL,0f,0f,0);
                        try { super.dispatchTouchEvent(cancel); }
                        finally { cancel.recycle(); }
                    }
                    return true;
                }
                if (action==MotionEvent.ACTION_DOWN) tracking=true;
                if (!tracking) return true;
                if (action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_CANCEL) tracking=false;
                return super.dispatchTouchEvent(event);
            }
        };
        scroll.setImportantForAutofill(ScrollView.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        scroll.setImportantForContentCapture(ScrollView.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        scroll.setBackgroundColor(background);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(ScrollView.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setSaveEnabled(false);
        body=column();
        if (!phone) body.addOnLayoutChangeListener((v,l,t,r,b,oldL,oldT,oldR,oldB)->{
            if (b-t!=oldB-oldT) stopRotary();
        });
        int x=dp(phone?20:21);
        body.setPadding(x,dp(phone?22:25),x,dp(phone?24:42));
        scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
    }

    private int dp(int value) { return Math.round(context.getResources().getDisplayMetrics().density*value); }
    private LinearLayout column() {
        var group=new LinearLayout(context);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setGravity(Gravity.CENTER_HORIZONTAL);
        return group;
    }
    private GradientDrawable shape(int color,int radius) {
        var drawable=new GradientDrawable();
        drawable.setCornerRadius(dp(radius));
        drawable.setColor(color);
        return drawable;
    }
    private LinearLayout.LayoutParams space(int top) {
        var params=new LinearLayout.LayoutParams(-1,-2);
        params.topMargin=dp(top);
        return params;
    }
    private TextView line(LinearLayout parent,String value,int color,int size,boolean bold,int gap) {
        TextView view=new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setGravity(phone?Gravity.START:Gravity.CENTER);
        view.setTypeface(Typeface.DEFAULT,bold?Typeface.BOLD:Typeface.NORMAL);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2),1);
        view.setSaveEnabled(false);
        parent.addView(view,space(gap));
        return view;
    }
    void title(String value) {
        line(body,value,ink,phone?27:16,true,0).setAccessibilityHeading(true);
    }
    void note(String value) { line(body,value,muted,phone?15:13,false,8); }

    void starting(boolean automatic) {
        clear();
        scroll.scrollTo(0,0);
        title("Безопасность");
        note(!BuildConfig.DEBUG?"Проверяем доступ…":automatic?"Включаем автообмен…":phone?"Готовим приём…":"Готовим отправку…");
    }

    void finding(Runnable cancel) {
        clear();
        scroll.scrollTo(0,0);
        findingTitle=line(body,phone?"Привязка часов":"Привязка",ink,phone?27:16,true,phone?0:8);
        findingTitle.setAccessibilityHeading(true);
        var card=column();
        card.setBackground(shape(surface,phone?24:20));
        int p=dp(phone?18:6);
        card.setPadding(p,p,p,p);
        body.addView(card,space(phone?18:6));
        liveHeadline=line(card,"Готовим Bluetooth",accent,phone?20:14,true,0);
        liveHeadline.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        if (!phone) {
            liveHeadline.setMinLines(2);
            liveHeadline.setGravity(Gravity.CENTER);
        } else {
            line(card,"Начните сверку и на часах. Держите устройства рядом до появления кода.",muted,15,false,10);
        }
        button("Отмена",warning,cancel);
    }

    void findingStage(String phase) {
        if (findingTitle==null) return;
        if (!phone) findingTitle.setText("SCAN".equals(phase)?"Поиск":"Привязка");
        updateProgress(switch (phase) {
            case "SCAN" -> phone?"Ищем телефон":"Начните сверку\nна телефоне";
            case "READY" -> "Ждём часы";
            case "CONNECT","DISCOVER","MTU" -> "Подключаемся";
            case "WAIT_CONNECT" -> "Повторяем попытку";
            case "TLS" -> "Готовим код";
            default -> "Готовим Bluetooth";
        });
    }

    boolean comparison(String value,Runnable match,Runnable cancel) {
        clear();
        if (value==null || !value.matches("[0-9A-F]{4} [0-9A-F]{4} [0-9A-F]{4}")) return false;
        title("Сверьте код");
        var groups=new LinearLayout(context) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int required=getPaddingLeft()+getPaddingRight();
                for (int i=0;i<getChildCount();i++) {
                    var item=(TextView)getChildAt(i);
                    required+=item.getPaddingLeft()+item.getPaddingRight()+
                        (int)Math.ceil(item.getPaint().measureText(item.getText().toString()))+1;
                }
                setOrientation(required>MeasureSpec.getSize(widthSpec)?VERTICAL:HORIZONTAL);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        groups.setGravity(Gravity.CENTER);
        groups.setBackground(shape(surface,phone?22:16));
        groups.setPadding(0,dp(phone?20:6),0,dp(phone?20:6));
        groups.setLayoutDirection(LinearLayout.LAYOUT_DIRECTION_LTR);
        groups.setImportantForAutofill(TextView.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        groups.setImportantForContentCapture(TextView.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        body.addView(groups,space(phone?18:6));
        for (String part:value.split(" ")) {
            var item=line(groups,part,amber,phone?31:16,true,0);
            item.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
            item.setGravity(Gravity.CENTER);
            item.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);
            item.setTextDirection(TextView.TEXT_DIRECTION_LTR);
            item.setPadding(dp(phone?6:2),dp(1),dp(phone?6:2),dp(1));
            item.setTextIsSelectable(false);
            item.setImportantForAutofill(TextView.IMPORTANT_FOR_AUTOFILL_NO);
        }
        if (phone) note("Сравните все три группы с кодом на часах. Если хотя бы один знак отличается, нажмите «Отмена».");
        button("Совпадает",accent,match);
        button("Отмена",warning,cancel);
        return true;
    }
    void button(String value,int color,Runnable click) {
        Button button=new Button(context);
        button.setText(value);
        button.setTextSize(phone?16:13);
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setMinHeight(dp(phone?52:48));
        button.setMinimumHeight(dp(phone?52:48));
        button.setMinimumWidth(0);
        button.setPadding(dp(10),dp(9),dp(10),dp(9));
        button.setStateListAnimator(null);
        button.setElevation(0f);
        button.setSaveEnabled(false);
        button.setFilterTouchesWhenObscured(true);
        button.setTextColor(color==accent?onAccent:color);
        int fill=color==accent?accent:color==warning?(light?0xFFFCE6E3:0xFF311F21):
            (light?surface:0xFF22262E);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x337F9291),shape(fill,28),null));
        Object owner=revision;
        button.setOnClickListener(v->{ if (owner==revision) click.run(); });
        body.addView(button,space(phone?12:8));
    }
    private void section(String value) {
        line(body,value,ink,phone?18:14,true,phone?26:16).setAccessibilityHeading(true);
    }

    static String planned(RunPlan.Status state,String time) {
        if (!BuildConfig.DEBUG) return "";
        return switch (state.windowKind()) {
            case RECEIVE -> "Следующий приём в "+time;
            case RETRY -> "Повтор в "+time;
            case REGULAR -> "Автообмен в "+time;
        };
    }

    static String status(String value,boolean running) {
        return status(value,running,false);
    }

    static String status(String value,boolean running,boolean savedIdle) {
        if (!BuildConfig.DEBUG) return "";
        if (RunPlan.startupIssue(value)) return running ?
            "Не удалось начать обмен по Bluetooth. Повтор запланирован." :
            "Проверьте доступ к Bluetooth.";
        return switch(value) {
            case "RUNNING","STARTING" -> "Идёт обмен";
            case "LISTENING" -> "Готов к приёму с часов";
            case "WAIT_LINK" -> "Записи сохранены. Ждём связи с телефоном.";
            case "EVENT_RECEIVED" -> "Изменения приняты";
            case "TIMEOUT_EVENT_RECEIVED","TIMEOUT_EVENT_DUPLICATE" ->
                "Записи сохранены. Время ожидания отключения часов истекло.";
            case "SCHEDULE_FAILED" -> "Обмен остановлен. Не удалось назначить следующий сеанс.";
            case "FAILED_TLS","ERROR_TLS" -> "Ошибка обработки защищённого пакета. Обмен остановлен.";
            case "ERROR_EVENT_RECEIVED","ERROR_EVENT_DUPLICATE" ->
                "Записи сохранены. Ошибка при завершении связи с часами.";
            case "EVENT_ACK" -> "Пакет подтверждён";
            case "EVENT_DUPLICATE" -> "Принято ранее · без дублей";
            case "EMPTY" -> running?"Автообмен · ждём новые записи":"Очередь пуста";
            case "LOW_POWER" -> "Заряд не выше 20%. Передача отложена.";
            case "POWER_WAIT" -> "Ждём заряд выше 20%";
            case "POWER_UNKNOWN" -> "Не удалось узнать заряд. Передача отложена.";
            case "COOLDOWN" -> "Пауза между попытками";
            case "EXPIRED" -> "Время передачи истекло";
            case "TIMEOUT_READY" -> running?"В прошлый раз данные не поступили":
                "Время ожидания истекло. Проверьте, что устройства рядом.";
            case "LOST","LOST_TLS","LOST_CONNECT","LOST_MTU","LOST_DISCOVER",
                 "WRITE_FAILED","READ_FAILED","WRITE_ERROR","READ_ERROR" -> "Связь прервалась";
            case "TIMEOUT_TLS" -> "Защищённый обмен не завершился вовремя";
            case "TIMEOUT_CONNECT","TIMEOUT_MTU","MTU_FAILED" -> "Нет ответа по Bluetooth";
            case "TIMEOUT_DISCOVER","DISCOVERY_FAILED","NO_SERVICE" -> "Сервис телефона не ответил. Очередь сохранена.";
            case "TIMEOUT_SCAN" -> running?"Записи сохранены. Поиск повторится автоматически.":
                "Телефон не найден. Очередь сохранена.";
            case "SEARCH_AGAIN" -> "Положите устройства рядом. Проверьте Bluetooth на телефоне. В разделе «Связь с часами» убедитесь, что автообмен включён.";
            case "PIN_REJECTED","KEY_ERROR","NO_TRUST" -> "Доступ закрыт. Проверьте доверенную пару.";
            case "BLOCKED" -> "Обмен остановлен. Проверьте доступ к Bluetooth и доверенную пару.";
            case "TLS_REJECTED","HANDSHAKE_FAILED","NO_CERT" -> "Защищённое соединение установить не удалось";
            case "INTERRUPTED" -> "Система прервала попытку. Очередь сохранена.";
            case "JOB_DEFERRED" -> "Система прервала попытку. Повторим в следующее окно.";
            case "BT_PAUSED" -> "Ждём включения Bluetooth";
            case "RESUME_DENIED" -> "Сеанс не восстановлен. Проверьте доверие и разрешения.";
            case "STOP_UNCONFIRMED" -> "Остановка автозапуска не подтверждена. Проверьте сохранённый сеанс.";
            case "NO_BT" -> "Проверьте Bluetooth и разрешения";
            case "RECOVERING" -> "Резервный приём";
            case "OFF","PAUSED" -> savedIdle?"Автообмен приостановлен":"Обмен выключен";
            default -> "Нет подтверждения. Проверьте связь и очередь.";
        };
    }

    private void permission(Consumer<Action> send) {
        note("Для связи по Bluetooth разрешите доступ к устройствам поблизости.");
        button("Разрешить Bluetooth",accent,()->send.accept(Action.ALLOW));
    }

    void revokePrompt(Runnable proceed,Runnable cancel) {
        title("Отозвать доверие?");
        note("Обмен остановится. Записи сохранятся. Чтобы восстановить связь, снова сверьте код.");
        note("После первой передачи доступ к этой истории можно вернуть только прежней паре устройств.");
        button("Отозвать на этом устройстве",warning,proceed);
        button("Отмена",ink,cancel);
    }

    // Delivery runs in the service. Only consent and device trust belong here.
    private void security(State s,Consumer<Action> send) {
        title("Безопасность");
        var card=column();
        card.setBackground(shape(surface,phone?24:18));
        int p=dp(phone?18:8);
        card.setPadding(p,p,p,p);
        body.addView(card,space(phone?18:6));
        String peer=phone?"Ваши часы":"Ваш телефон";
        line(card,s.active?peer:s.trust,s.active?accent:ink,phone?20:14,true,0);
        if (s.active && !s.cleanupRequired) {
            String access=!s.allowed?"Нет доступа к Bluetooth":
                s.running?"Доступ разрешён":s.saved?"Доступ пока ограничен":"Доступ приостановлен";
            line(card,access,muted,phone?16:13,false,5);
        }
        if (!s.notice.isEmpty()) note(s.notice);
        if (s.cleanupRequired || !s.active && s.saved) {
            note("Осталось удалить прежнее разрешение. Записи сохранятся.");
            button("Завершить отмену",warning,()->send.accept(Action.WITHDRAW));
        } else if (!s.allowed) {
            permission(send);
        } else if (!s.active) {
            note(phone?"На часах откройте «Настройки» → «Безопасность». Сверьте все три группы кода и подтвердите на обоих устройствах.":
                "На телефоне откройте «Данные» → «Безопасность». Подтвердите только одинаковые коды.");
            button("Сверить код",accent,()->send.accept(Action.PAIR));
        } else if (!s.saved && !s.running) {
            note("Записи сохраняются. Разрешение действует только для этой пары.");
            button("Разрешить доступ",accent,()->send.accept(Action.RESUME));
        } else {
            if (phone) note("Новые записи с часов появляются автоматически. Доступ можно приостановить без удаления истории.");
            if (!s.running) note("Проверьте Bluetooth и разрешения приложения.");
            button("Приостановить доступ",ink,()->send.accept(Action.STOP));
        }
        if (s.active || s.pending)
            button("Отозвать доверие",warning,()->send.accept(Action.REVOKE));
        button("Назад",ink,()->send.accept(Action.BACK));
    }

    void show(State s,Consumer<Action> send) {
        // A status-only refresh can keep the trajectory. The layout listener
        // cancels it if the scroll range changes. Always invalidate old clicks.
        invalidateActions();
        body.removeAllViews();
        if (!BuildConfig.DEBUG) security(s,send);
        else debugPanel(s,send);
    }

    private void debugPanel(State s,Consumer<Action> send) {
        if (BuildConfig.DEBUG) {
            boolean paused=s.active && !s.running && s.saved && !s.cleanupRequired && s.allowed &&
                status("OFF",false,true).equals(s.exchange) && s.notice.isEmpty();
            title(phone?"Связь с часами":paused?"Автообмен":s.active?"Телефон":"Связь с телефоном");
            var card=column();
            card.setBackground(shape(surface,phone?24:22));
            int p=dp(phone?18:8);
            card.setPadding(p,p,p,p);
            body.addView(card,space(phone?18:6));
            int color=s.active?accent:amber;
            boolean deferred="JOB_DEFERRED".equals(s.previousCode) && s.running;
            boolean missed=!phone && s.active && s.running &&
                ("TIMEOUT_SCAN".equals(s.previousCode) || "SEARCH_AGAIN".equals(s.previousCode));
            boolean compact=missed || !phone && (paused || s.active && s.running && (s.sync.getFrozen()>0 || deferred));
            String previous=s.previousCode.isEmpty()?"":status(s.previousCode,s.running);
            if (deferred) previous=phone?
                "Android прервал приём. Телефон снова будет ждать часы по расписанию." :
                "Android прервал передачу. Записи остались в очереди.";
            if (phone) {
                var trust=line(card,s.trust,color,15,true,0);
                var dot=shape(color,5);
                dot.setBounds(0,0,dp(9),dp(9));
                trust.setCompoundDrawablesRelative(dot,null,null,null);
                trust.setCompoundDrawablePadding(dp(8));
            } else if (!compact) line(card,s.trust,color,13,true,0);
            if (!s.notice.isEmpty()) line(card,s.notice,ink,phone?15:13,false,6);
            if (s.active) {
                boolean permissionMissing=s.saved && !s.running && !s.cleanupRequired && !s.allowed;
                String headline=permissionMissing?"Нет разрешения Bluetooth":paused && !phone?"На паузе":s.exchange;
                var label=line(card,headline,permissionMissing || paused?amber:ink,phone?22:14,true,phone?12:compact?0:5);
                if (paused && phone)
                    line(card,"Записи остаются на часах до подтверждения приёма. Проверьте, включён ли автообмен и на часах.",muted,15,false,8);
                if (s.running) liveHeadline=label;
                if (!compact && !previous.isEmpty()) line(card,previous,muted,phone?14:12,false,5);
            }
            if (!phone && (s.active || s.sync.getPending()>0)) {
                line(card,s.sync.getPending()==0?"Очередь пуста":"В очереди · "+s.sync.getPending(),muted,13,false,5);
                if (s.sync.getFrozen()>0) {
                    line(card,"Из них "+s.sync.getFrozen()+" без ответа",amber,12,true,4);
                    if (missed) previous="Телефон не найден. "+previous;
                }
                else if (missed) line(card,"Телефон не найден",amber,12,true,4);
                else if (compact && deferred) line(card,"Прервано системой",amber,12,true,4);
            }
            if (phone && s.confirmed!=null) {
                line(card,"Последний приём",muted,14,false,16);
                line(card,s.confirmed,ink,16,true,3);
                line(card,"Всего принято изменений · "+s.sync.getCommitted(),muted,14,false,5);
            } else if (phone && s.active) line(card,"С часов пока нет записей",muted,14,false,10);
            if (s.running) {
                button(compact?"Остановить":"Остановить обмен",warning,()->send.accept(Action.STOP));
                // Start the explanation below the lower arc, where the next line
                // would otherwise show only its middle on a round display.
                if (compact && !previous.isEmpty()) line(body,previous,muted,13,false,32);
                if (s.saved && s.afterUnlock) note("Автообмен возобновится после перезагрузки и разблокировки.");
            } else if (s.cleanupRequired) {
                note("Автообмен выключен. Завершите отмену, чтобы убрать прежние настройки запуска. Записи сохранятся.");
                button("Завершить отмену",warning,()->send.accept(Action.WITHDRAW));
            } else if (s.saved) {
                boolean boot=s.afterUnlock && s.bootOption;
                String restart=boot?"Автозапуск включён. После перезагрузки разблокируйте устройство." :
                    "После перезагрузки обмен нужно включить вручную.";
                if (!s.active) note("Сохранённые настройки не действуют без доверенной пары.");
                else if (!paused || phone) note(restart);
                if (s.active && !s.allowed) {
                    permission(send);
                } else if (s.active) {
                    button(phone?"Возобновить автообмен":"Возобновить",accent,
                        ()->send.accept(boot?Action.RESUME:Action.AUTO));
                    if (paused && !phone) line(body,restart,muted,13,false,32);
                    note(phone?"Приём запланирован каждые 30 минут. Android может задержать попытку.":
                        "Часы отправляют записи по расписанию. Проверьте автообмен на телефоне.");
                }
                button(s.afterUnlock?"Отменить автозапуск":"Выключить автообмен",warning,
                    ()->send.accept(Action.WITHDRAW));
                note(s.active?"Пара и записи сохранятся.":"Записи сохранятся.");
            } else if (!s.allowed) {
                permission(send);
            } else if (!s.active) {
                note("Откройте связь на обоих устройствах. Если три группы кода различаются, отмените сверку.");
                button(s.pending?"Продолжить сверку":"Создать пару",accent,()->send.accept(Action.PAIR));
            } else {
                button(phone?"Принять сейчас":"Отправить сейчас",accent,()->send.accept(Action.ONCE));
                if (phone) note("Затем на часах нажмите «Отправить сейчас».");
                else line(body,"Сначала нажмите «Принять сейчас» на телефоне.",muted,13,false,28);
                section("Автообмен");
                note(phone?"Включите на обоих устройствах. Часы будут передавать накопленные записи по расписанию.":"Включите и на телефоне, и на часах.");
                button("Включить автообмен",ink,()->send.accept(Action.AUTO));
                if (s.bootOption) {
                    button("Включить и после перезагрузки",ink,()->send.accept(Action.RESUME));
                    note("Обмен возобновится после разблокировки. Остановка отменяет автозапуск.");
                }
            }
            if (!phone && s.sync.getFrozen()>0)
                note("Пакет без ответа входит в очередь. При повторе телефон не добавит дубли.");
            if (!phone && s.confirmed!=null) {
                section("Последний ответ");
                line(body,s.confirmed,muted,13,false,5);
                line(body,"Всего подтверждено · "+s.sync.getCommitted(),muted,13,false,5);
            }
            if (s.active || s.pending) {
                section("Доверие");
                if (compact) line(body,s.trust,accent,13,true,5);
                if (BuildConfig.DEBUG && s.active && s.allowed && !s.running && !s.saved)
                    button("Сверить пару заново",ink,()->send.accept(Action.PAIR));
                button("Отозвать доверие",warning,()->send.accept(Action.REVOKE));
            }
            button("Назад",ink,()->send.accept(Action.BACK));
        }
    }
}
