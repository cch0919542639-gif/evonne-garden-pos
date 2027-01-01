package com.pos.tablet;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * 輕量區網 Web 點餐伺服器 (Port 8088)
 * 供門市閒置 iPad / 手機透過 Safari 連線點餐（離線區網亦可使用），送單後即時傳入主機待接單列。
 */
public class LocalWebOrderServer {

    public static final int PORT = 8088;

    public interface OrderReceiver {
        List<MainActivity.MenuItem> getMenuItems();
        List<MainActivity.DrinkUpgradeOption> getMealDrinkPool();
        String getStoreName();
        void onOrderReceived(CloudSyncManager.PendingQrOrder order);
        List<MainActivity.OrderRecord> getActiveOrders();
        List<CloudSyncManager.PendingQrOrder> getPendingQrOrders();
        boolean toggleOrderServed(long dbId);
    }

    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private Thread acceptThread;
    private final OrderReceiver receiver;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public LocalWebOrderServer(OrderReceiver receiver) {
        this.receiver = receiver;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket(PORT);
            running = true;
            acceptThread = new Thread(new Runnable() {
                @Override public void run() {
                    while (running) {
                        try {
                            final Socket client = serverSocket.accept();
                            new Thread(new Runnable() {
                                @Override public void run() { handleClient(client); }
                            }).start();
                        } catch (Exception e) {
                            if (running) PosPrintEngine.addTechLog("Web點餐Server異常: " + e.getMessage());
                        }
                    }
                }
            }, "LocalWebOrderServer");
            acceptThread.start();
            return true;
        } catch (Exception e) {
            PosPrintEngine.addTechLog("啟動 iPad 區網點餐 Server 失敗: " + e.getMessage());
            running = false;
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
        serverSocket = null;
    }

    public boolean isRunning() {
        return running;
    }

    public static String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                NetworkInterface intf = en.nextElement();
                if (intf.isLoopback() || !intf.isUp()) continue;
                Enumeration<InetAddress> addrs = intf.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    private String readAsciiLine(java.io.InputStream in) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') break;
            if (prev != -1) baos.write(prev);
            prev = cur;
        }
        if (prev != -1 && prev != '\r') baos.write(prev);
        if (cur == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private String readExactUtf8Body(java.io.InputStream in, int contentLen) throws Exception {
        byte[] buf = new byte[contentLen];
        int readTotal = 0;
        while (readTotal < contentLen) {
            int r = in.read(buf, readTotal, contentLen - readTotal);
            if (r < 0) break;
            readTotal += r;
        }
        return new String(buf, 0, readTotal, StandardCharsets.UTF_8);
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(8000);
            java.io.InputStream in = client.getInputStream();
            String reqLine = readAsciiLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;

            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/";
            int qIdx = path.indexOf('?');
            if (qIdx >= 0) path = path.substring(0, qIdx);

            int contentLen = 0;
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("content-length:")) {
                    try { contentLen = Integer.parseInt(line.substring(15).trim()); } catch (Exception ignored) {}
                }
            }

            if ("POST".equalsIgnoreCase(method) && "/api/order".equals(path)) {
                if (contentLen <= 0 || contentLen > 262144) {
                    sendResponse(client, 400, "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"Invalid body\"}");
                    return;
                }
                String body = readExactUtf8Body(in, contentLen);
                String err = processIncomingOrder(body);
                if (err == null) {
                    sendResponse(client, 200, "application/json; charset=utf-8", "{\"ok\":true}");
                } else {
                    sendResponse(client, 400, "application/json; charset=utf-8",
                        new JSONObject().put("ok", false).put("error", err).toString());
                }
            } else if ("POST".equalsIgnoreCase(method) && "/api/order/served".equals(path)) {
                if (contentLen <= 0 || contentLen > 4096) {
                    sendResponse(client, 400, "application/json; charset=utf-8", "{\"ok\":false}");
                    return;
                }
                JSONObject req = new JSONObject(readExactUtf8Body(in, contentLen));
                final long dbId = req.optLong("dbId", -1);
                boolean ok = dbId > 0 && receiver.toggleOrderServed(dbId);
                sendResponse(client, 200, "application/json; charset=utf-8", "{\"ok\":" + ok + "}");
            } else if ("GET".equalsIgnoreCase(method) && "/api/orders".equals(path)) {
                sendResponse(client, 200, "application/json; charset=utf-8", buildOrdersJson());
            } else if ("GET".equalsIgnoreCase(method) && "/api/menu".equals(path)) {
                sendResponse(client, 200, "application/json; charset=utf-8", buildMenuJson());
            } else {
                sendResponse(client, 200, "text/html; charset=utf-8", buildHtmlPage());
            }
        } catch (Exception e) {
            try { sendResponse(client, 500, "text/plain; charset=utf-8", "Server Error"); } catch (Exception ignored) {}
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    private String processIncomingOrder(String jsonBody) {
        try {
            JSONObject obj = new JSONObject(jsonBody);
            String table = obj.optString("table", "1桌").trim();
            if (table.isEmpty()) table = "1桌";
            String note = obj.optString("note", "").trim();
            JSONArray itemsArr = obj.optJSONArray("items");
            if (itemsArr == null || itemsArr.length() == 0) return "購物車不可為空";

            final CloudSyncManager.PendingQrOrder order = new CloudSyncManager.PendingQrOrder();
            order.orderId = "IPAD-" + (System.currentTimeMillis() % 1000000L);
            order.time = new SimpleDateFormat("HH:mm", Locale.TAIWAN).format(new Date());
            order.table = table;
            order.paymentPref = obj.optString("paymentPref", "待結帳");
            order.customerNote = note;

            int sum = 0;
            for (int i = 0; i < itemsArr.length(); i++) {
                JSONObject it = itemsArr.getJSONObject(i);
                int qty = Math.max(1, it.optInt("qty", 1));
                int unit = Math.max(0, it.optInt("unitPrice", 0));
                CloudSyncManager.PendingQrItem qi = new CloudSyncManager.PendingQrItem();
                qi.name = it.optString("name", "").trim();
                if (qi.name.isEmpty()) continue;
                qi.qty = qty;
                qi.unitPrice = unit;
                qi.choice = it.optString("choice", "");
                qi.sweet = it.optString("sweet", "5分半糖");
                qi.ice = it.optString("ice", "8分少冰");
                qi.mealDrinkName = it.optString("mealDrinkName", "");
                qi.mealDrinkDiff = Math.max(0, it.optInt("mealDrinkDiff", 0));
                qi.mealDrinkSweet = it.optString("mealDrinkSweet", "無糖");
                qi.mealDrinkIce = it.optString("mealDrinkIce", "3分微冰");
                JSONArray adArr = it.optJSONArray("addons");
                if (adArr != null) {
                    for (int aIdx = 0; aIdx < adArr.length(); aIdx++) {
                        JSONObject ao = adArr.optJSONObject(aIdx);
                        if (ao != null && !ao.optString("name", "").trim().isEmpty()) {
                            qi.addons.add(new MainActivity.AddonOption(
                                ao.optString("name", "").trim(), Math.max(0, ao.optInt("price", 0))));
                        }
                    }
                }
                qi.note = it.optString("note", "");
                order.items.add(qi);
                sum += unit * qty;
            }
            if (order.items.isEmpty()) return "無有效品項";
            order.total = sum;

            mainHandler.post(new Runnable() {
                @Override public void run() { receiver.onOrderReceived(order); }
            });
            return null;
        } catch (Exception e) {
            return "資料格式錯誤: " + e.getMessage();
        }
    }

    private String buildMenuJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("storeName", receiver.getStoreName());
            JSONArray arr = new JSONArray();
            for (MainActivity.MenuItem m : receiver.getMenuItems()) {
                JSONObject o = new JSONObject();
                o.put("id", m.id);
                o.put("cat", m.cat);
                o.put("name", m.name);
                o.put("sub", m.sub);
                o.put("price", m.price);
                o.put("isDrink", m.isDrink);
                o.put("hasFreeTea", m.hasFreeTea);
                o.put("fixedSweet", m.fixedSweet);
                o.put("coldOnly", m.coldOnly);
                o.put("isThickMilk", m.isThickMilk);
                JSONArray ch = new JSONArray();
                if (m.choices != null) for (String c : m.choices) ch.put(c);
                o.put("choices", ch);
                JSONArray ad = new JSONArray();
                MainActivity.AddonOption[] pool = getAddonsForItem(m);
                if (pool != null) {
                    for (MainActivity.AddonOption a : pool) {
                        JSONObject ao = new JSONObject();
                        ao.put("name", a.name);
                        ao.put("price", a.price);
                        ad.put(ao);
                    }
                }
                o.put("addons", ad);
                arr.put(o);
            }
            root.put("menu", arr);

            JSONArray mdArr = new JSONArray();
            List<MainActivity.DrinkUpgradeOption> mdPool = receiver.getMealDrinkPool();
            if (mdPool != null) {
                for (MainActivity.DrinkUpgradeOption d : mdPool) {
                    JSONObject mo = new JSONObject();
                    mo.put("group", d.group);
                    mo.put("name", d.name);
                    mo.put("diffPrice", d.diffPrice);
                    mo.put("fixedSweet", d.fixedSweet);
                    mo.put("coldOnly", d.coldOnly);
                    mo.put("isThickMilk", d.isThickMilk);
                    mdArr.put(mo);
                }
            }
            root.put("mealDrinks", mdArr);
        } catch (Exception ignored) {}
        return root.toString();
    }

    private MainActivity.AddonOption[] getAddonsForItem(MainActivity.MenuItem m) {
        if (m == null) return null;
        if (m.isDrink) return m.isThickMilk ? MainActivity.ADDONS_THICK_MILK : MainActivity.ADDONS_DRINK_COMMON;
        if ("義大利麵&飯食".equals(m.cat) || "個人比薩7.5吋".equals(m.cat)) return MainActivity.ADDONS_PASTA_PIZZA;
        if ("簡餐(五穀飯)".equals(m.cat)) return MainActivity.ADDONS_SET_MEAL;
        return null;
    }

    private String buildOrdersJson() {
        JSONObject root = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            List<CloudSyncManager.PendingQrOrder> pending = receiver.getPendingQrOrders();
            if (pending != null) {
                for (CloudSyncManager.PendingQrOrder po : pending) {
                    JSONObject o = new JSONObject();
                    o.put("uid", "Q-" + (po.orderId != null ? po.orderId : (po.table + po.time)));
                    o.put("dbId", -1);
                    o.put("callNum", "待接單");
                    o.put("orderType", po.table);
                    o.put("time", po.time);
                    o.put("paymentMethod", po.paymentPref);
                    o.put("total", po.total);
                    o.put("kitchenServed", false);
                    o.put("isPendingAccept", true);
                    JSONArray its = new JSONArray();
                    for (CloudSyncManager.PendingQrItem qi : po.items) {
                        JSONObject io = new JSONObject();
                        io.put("name", qi.name);
                        io.put("qty", qi.qty);
                        StringBuilder ms = new StringBuilder();
                        if (qi.choice != null && !qi.choice.isEmpty()) ms.append(qi.choice).append(" ");
                        if (qi.mealDrinkName != null && !qi.mealDrinkName.isEmpty()) ms.append("附:").append(qi.mealDrinkName).append(" ");
                        if (qi.sweet != null && !qi.sweet.isEmpty()) ms.append(qi.sweet).append("/");
                        if (qi.ice != null && !qi.ice.isEmpty()) ms.append(qi.ice).append(" ");
                        if (qi.note != null && !qi.note.isEmpty()) ms.append("備註:").append(qi.note);
                        io.put("mod", ms.toString().trim());
                        its.put(io);
                    }
                    o.put("items", its);
                    arr.put(o);
                }
            }
            List<MainActivity.OrderRecord> active = receiver.getActiveOrders();
            if (active != null) {
                for (MainActivity.OrderRecord rec : active) {
                    if (rec.voided) continue;
                    JSONObject o = new JSONObject();
                    o.put("uid", "DB-" + rec.dbId + "-" + rec.callNum);
                    o.put("dbId", rec.dbId);
                    o.put("callNum", rec.callNum);
                    o.put("orderType", rec.orderType);
                    o.put("time", rec.time);
                    o.put("paymentMethod", rec.paymentMethod);
                    o.put("total", rec.total);
                    o.put("kitchenServed", rec.kitchenServed);
                    o.put("isPendingAccept", false);
                    JSONArray its = new JSONArray();
                    for (MainActivity.CartItem ci : rec.items) {
                        JSONObject io = new JSONObject();
                        io.put("name", ci.menu.name);
                        io.put("qty", ci.qty);
                        io.put("mod", ci.getModSummary());
                        its.put(io);
                    }
                    o.put("items", its);
                    arr.put(o);
                }
            }
            root.put("orders", arr);
        } catch (Exception ignored) {}
        return root.toString();
    }

    private void sendResponse(Socket client, int code, String contentType, String body) throws Exception {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " OK\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + bodyBytes.length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        OutputStream out = client.getOutputStream();
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(bodyBytes);
        out.flush();
    }

    private String buildHtmlPage() {
        return "<!DOCTYPE html><html lang='zh-Hant'><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no'>"
            + "<meta name='apple-mobile-web-app-capable' content='yes'>"
            + "<title>iPad 店員點餐副機</title>"
            + "<style>"
            + "*{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,sans-serif}"
            + "body{margin:0;background:#0f172a;color:#f8fafc;display:flex;flex-direction:column;height:100vh}"
            + ".top{background:#1e293b;padding:10px 14px;display:flex;align-items:center;gap:10px;border-bottom:1px solid #334155}"
            + ".top h2{margin:0;font-size:17px;color:#34d399;flex:1}"
            + "select,input{background:#0f172a;color:#fff;border:1px solid #475569;border-radius:8px;padding:8px 10px;font-size:15px}"
            + ".main{display:flex;flex:1;overflow:hidden}"
            + ".left{flex:62;display:flex;flex-direction:column;padding:10px;overflow:hidden}"
            + ".cats{display:flex;gap:6px;overflow-x:auto;padding-bottom:8px;flex-shrink:0}"
            + ".cat{padding:8px 14px;border-radius:8px;border:none;background:#1e293b;color:#cbd5e1;font-size:14px;font-weight:700;white-space:nowrap}"
            + ".cat.act{background:#10b981;color:#052e16}"
            + ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(145px,1fr));gap:8px;overflow-y:auto;padding-bottom:20px}"
            + ".item{background:#1e293b;border:1px solid #334155;border-radius:10px;padding:10px;text-align:left;color:#fff}"
            + ".item b{display:block;font-size:15px;margin-bottom:4px}.item span{color:#fbbf24;font-weight:700;font-size:14px}"
            + ".right{flex:38;background:#1e293b;border-left:1px solid #334155;display:flex;flex-direction:column;padding:10px}"
            + ".clist{flex:1;overflow-y:auto}"
            + ".crow{background:#0f172a;border:1px solid #334155;border-radius:8px;padding:8px;margin-bottom:6px}"
            + ".btn{border:none;border-radius:8px;padding:10px 14px;font-size:15px;font-weight:700;cursor:pointer}"
            + ".send{background:#10b981;color:#052e16;width:100%;font-size:17px;padding:13px}"
            + ".modal{position:fixed;inset:0;background:rgba(0,0,0,.7);display:none;align-items:center;justify-content:center;z-index:99}"
            + ".mbox{background:#1e293b;border:1px solid #475569;border-radius:12px;padding:16px;width:92%;max-width:560px;max-height:86vh;overflow-y:auto}"
            + ".chips{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0}"
            + ".chip{padding:7px 12px;border-radius:6px;border:1px solid #475569;background:#0f172a;color:#e2e8f0;font-size:13px}"
            + ".chip.sel{background:#38bdf8;color:#0f172a;border-color:#38bdf8;font-weight:700}"
            + "</style></head><body>"
            + "<div class='top'><h2 id='storeTitle'>🌿 副機點餐 & 內場看板</h2>"
            + "<button class='btn' id='tabPosBtn' style='background:#10b981;color:#052e16' onclick='switchMode(\"pos\")'>🍽️ 點餐</button>"
            + "<button class='btn' id='tabKdsBtn' style='background:#334155;color:#fff' onclick='switchMode(\"kds\")'>👨‍🍳 內場看單</button>"
            + "<select id='tblSel'><option>外帶</option><option>1桌</option><option>2桌</option><option>3桌</option>"
            + "<option>4桌</option><option>5桌</option><option>6桌</option><option>7桌</option><option>8桌</option>"
            + "<option>9桌</option><option>10桌</option><option>11桌</option><option>12桌</option><option>13桌</option><option>外送</option></select>"
            + "<button class='btn' style='background:#334155;color:#fff' onclick='refreshCurrent()'>🔄</button></div>"
            + "<div class='main' id='posView'><div class='left'><div id='cats' class='cats'></div><div id='grid' class='grid'></div></div>"
            + "<div class='right'><div style='display:flex;justify-content:space-between;align-items:center;margin-bottom:8px'>"
            + "<b style='font-size:15px'>🛒 已點明細</b><button class='btn' style='background:#475569;color:#fff;padding:5px 10px;font-size:12px' onclick='cart=[];renderCart()'>清空</button></div>"
            + "<div id='clist' class='clist'></div>"
            + "<div style='border-top:1px solid #334155;padding-top:8px'>"
            + "<input id='ordNote' placeholder='整單備註 (選填)' style='width:100%;margin-bottom:8px'>"
            + "<button class='btn send' id='btnSend' onclick='submitOrder()'>🚀 送單至主機 ($0)</button></div></div></div>"
            + "<div id='kdsView' style='display:none;flex:1;flex-direction:column;padding:12px;overflow:hidden'>"
            + "<div id='newOrderBanner' style='display:none;background:#dc2626;color:#fff;padding:10px 14px;border-radius:8px;font-weight:700;font-size:16px;margin-bottom:8px;align-items:center;justify-content:space-between;gap:10px'>"
            + "<span id='newOrderText'></span>"
            + "<button class='btn' style='background:#fff;color:#dc2626;padding:6px 14px' onclick='stopAlertLoop()'>🔕 關閉鈴聲</button></div>"
            + "<div style='display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:10px'>"
            + "<button class='btn' id='fltUnserved' style='background:#f59e0b;color:#052e16' onclick='kdsOnlyUnserved=true;renderOrders()'>🍳 只看未出餐</button>"
            + "<button class='btn' id='fltAll' style='background:#334155;color:#fff' onclick='kdsOnlyUnserved=false;renderOrders()'>📋 顯示全部當日單</button>"
            + "<select id='alertDurSel' onchange='saveAlertDur()' style='padding:8px 10px;font-size:14px;font-weight:700'>"
            + "<option value='0'>🔕 靜音 (0秒)</option><option value='5'>🔔 響鈴 5 秒</option><option value='10'>🔔 響鈴 10 秒</option>"
            + "<option value='20' selected>🔔 響鈴 20 秒</option><option value='30'>🔔 響鈴 30 秒</option><option value='60'>🔔 響鈴 60 秒</option></select>"
            + "<button class='btn' id='btnAudioTest' style='background:#ef4444;color:#fff' onclick='toggleTestAlert()'>🔊 測試最大警示音</button>"
            + "<span id='kdsStat' style='margin-left:auto;color:#93c5fd;font-size:14px'></span></div>"
            + "<div id='kdsGrid' style='display:grid;grid-template-columns:repeat(auto-fill,minmax(260px,1fr));gap:10px;overflow-y:auto;padding-bottom:20px'></div></div>"
            + "<div class='modal' id='modal'><div class='mbox'><h3 id='mName' style='margin:0 0 8px'></h3>"
            + "<div id='mOpts'></div><input id='mNote' placeholder='單品備註' style='width:100%;margin:8px 0'>"
            + "<div style='display:flex;gap:8px;margin-top:10px'><button class='btn' style='flex:1;background:#475569;color:#fff' onclick='closeModal()'>取消</button>"
            + "<button class='btn' id='btnConfirmModal' style='flex:2;background:#10b981;color:#052e16' onclick='confirmModal()'>加入點菜單</button></div></div></div>"
            + "<script>"
            + "let MENU=[],MEAL_DRINKS=[],CATS=[],curCat='',cart=[],curItem=null,selChoice='',selSweet='5分半糖',selIce='8分少冰',selAddons=[],selMdGroup='',selMdName='毛尖綠茶',selMdDiff=0,curMode='pos',ORDERS=[],kdsOnlyUnserved=true;"
            + "let knownOrderUids=null,audioCtx=null,audioUnlocked=false,alertTimer=null,alertEndAt=0;"
            + "let alertDurSec=parseInt(localStorage.getItem('pos_kds_alert_sec')||'20',10);if(isNaN(alertDurSec))alertDurSec=20;"
            + "setTimeout(()=>{const s=document.getElementById('alertDurSel');if(s)s.value=String(alertDurSec);},50);"
            + "function saveAlertDur(){const s=document.getElementById('alertDurSel');if(s){alertDurSec=parseInt(s.value,10)||0;localStorage.setItem('pos_kds_alert_sec',String(alertDurSec));}}"
            + "function unlockAudio(){try{const AC=window.AudioContext||window.webkitAudioContext;if(!AC)return;if(!audioCtx)audioCtx=new AC();"
            + "if(audioCtx.state==='suspended')audioCtx.resume();audioUnlocked=true;"
            + "const b=document.getElementById('btnAudioTest');if(b&&!alertTimer)b.innerText='🔊 警示音已就緒(試聽)';}catch(e){}}"
            + "document.addEventListener('touchstart',unlockAudio,{once:true});document.addEventListener('click',unlockAudio,{once:true});"
            + "function playOneBurst(){try{unlockAudio();if(!audioCtx)return;const comp=audioCtx.createDynamicsCompressor();"
            + "comp.threshold.setValueAtTime(-6,audioCtx.currentTime);comp.ratio.setValueAtTime(12,audioCtx.currentTime);comp.connect(audioCtx.destination);"
            + "const notes=[988,1318,988,1318];notes.forEach((freq,idx)=>{const t=audioCtx.currentTime+idx*0.20;"
            + "const osc=audioCtx.createOscillator(),g=audioCtx.createGain();osc.type='square';osc.frequency.setValueAtTime(freq,t);"
            + "g.gain.setValueAtTime(1.0,t);g.gain.exponentialRampToValueAtTime(0.01,t+0.18);osc.connect(g);g.connect(comp);osc.start(t);osc.stop(t+0.19);});}catch(e){}}"
            + "function stopAlertLoop(){if(alertTimer){clearInterval(alertTimer);alertTimer=null;}alertEndAt=0;"
            + "const bn=document.getElementById('newOrderBanner');if(bn)bn.style.display='none';"
            + "const b=document.getElementById('btnAudioTest');if(b)b.innerText=audioUnlocked?'🔊 警示音已就緒(試聽)':'🔊 測試最大警示音';}"
            + "function startAlertLoop(label,durSec){stopAlertLoop();const sec=(typeof durSec==='number')?durSec:alertDurSec;if(sec<=0)return;"
            + "alertEndAt=Date.now()+sec*1000;const bn=document.getElementById('newOrderBanner'),bt=document.getElementById('newOrderText');"
            + "const upd=()=>{const rem=Math.max(0,Math.ceil((alertEndAt-Date.now())/1000));if(bt)bt.innerText=label+'（響鈴倒數 '+rem+' 秒）';};"
            + "if(bn){bn.style.display='flex';upd();}playOneBurst();"
            + "const btn=document.getElementById('btnAudioTest');if(btn)btn.innerText='🔕 停止響鈴';"
            + "alertTimer=setInterval(()=>{if(Date.now()>=alertEndAt){stopAlertLoop();return;}upd();playOneBurst();},1300);}"
            + "function toggleTestAlert(){unlockAudio();if(alertTimer){stopAlertLoop();}else{startAlertLoop('🔔 測試響鈴中',Math.max(5,alertDurSec||10));}}"
            + "function switchMode(m){unlockAudio();curMode=m;document.getElementById('posView').style.display=m==='pos'?'flex':'none';"
            + "document.getElementById('kdsView').style.display=m==='kds'?'flex':'none';"
            + "document.getElementById('tabPosBtn').style.background=m==='pos'?'#10b981':'#334155';document.getElementById('tabPosBtn').style.color=m==='pos'?'#052e16':'#fff';"
            + "document.getElementById('tabKdsBtn').style.background=m==='kds'?'#38bdf8':'#334155';document.getElementById('tabKdsBtn').style.color=m==='kds'?'#0f172a':'#fff';"
            + "if(m==='kds')loadOrders(false);}"
            + "function refreshCurrent(){if(curMode==='kds')loadOrders(false);else loadMenu();}"
            + "async function loadOrders(allowAlert){try{const r=await fetch('/api/orders');const d=await r.json();const incoming=d.orders||[];"
            + "const nextUids=new Set(incoming.map(o=>o.uid||(o.callNum+'_'+o.time+'_'+o.orderType)));"
            + "let newOrders=[];if(knownOrderUids!==null){newOrders=incoming.filter(o=>!knownOrderUids.has(o.uid||(o.callNum+'_'+o.time+'_'+o.orderType)));}"
            + "knownOrderUids=nextUids;ORDERS=incoming;renderOrders();"
            + "if(allowAlert&&newOrders.length>0){startAlertLoop('🔔 新訂單進來！'+newOrders.map(x=>x.callNum+'['+x.orderType+']').join('、'));}}catch(e){}}"
            + "function renderOrders(){document.getElementById('fltUnserved').style.background=kdsOnlyUnserved?'#f59e0b':'#334155';"
            + "document.getElementById('fltUnserved').style.color=kdsOnlyUnserved?'#052e16':'#fff';"
            + "document.getElementById('fltAll').style.background=!kdsOnlyUnserved?'#38bdf8':'#334155';"
            + "document.getElementById('fltAll').style.color=!kdsOnlyUnserved?'#0f172a':'#fff';"
            + "const list=kdsOnlyUnserved?ORDERS.filter(o=>!o.kitchenServed):ORDERS;"
            + "const unservedCnt=ORDERS.filter(o=>!o.kitchenServed).length;"
            + "document.getElementById('kdsStat').innerText='未出餐：'+unservedCnt+' 單 ｜ 總計：'+ORDERS.length+' 單';"
            + "document.getElementById('kdsGrid').innerHTML=list.length?list.map(o=>{const bd=o.isPendingAccept?'#f59e0b':(o.kitchenServed?'#10b981':'#38bdf8');"
            + "const tag=o.isPendingAccept?'🔔待主機接單':(o.kitchenServed?'✅已出完':'🍳出餐中');"
            + "const btn=o.dbId>0?`<button class='btn' style='width:100%;margin-top:8px;background:${o.kitchenServed?'#475569':'#10b981'};color:${o.kitchenServed?'#fff':'#052e16'}' onclick='toggleServed(${o.dbId})'>${o.kitchenServed?'↩️ 改回出餐中':'✅ 標記已出完'}</button>`:'';"
            + "return `<div style='background:#1e293b;border:2px solid ${bd};border-radius:10px;padding:10px;display:flex;flex-direction:column'>"
            + "<div style='display:flex;justify-content:space-between;align-items:center;border-bottom:1px solid #334155;padding-bottom:6px;margin-bottom:6px'>"
            + "<b style='font-size:16px;color:#fcd34d'>${o.callNum} [${o.orderType}]</b><span style='font-size:12px;color:#cbd5e1'>${o.time} · ${tag}</span></div>"
            + "<div style='flex:1'>${(o.items||[]).map(it=>`<div style='margin-bottom:5px'><b>${it.name} ×${it.qty}</b>"
            + "${it.mod&&it.mod!=='標準'?`<div style='font-size:12px;color:#93c5fd'>└ ${it.mod}</div>`:''}</div>`).join('')}</div>"
            + "<div style='font-size:12px;color:#94a3b8;margin-top:4px'>${o.paymentMethod} · $${o.total}</div>${btn}</div>`;}).join(''):'<div style=\"color:#94a3b8;padding:20px\">目前沒有符合的訂單</div>';}"
            + "async function toggleServed(dbId){await fetch('/api/order/served',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({dbId})});loadOrders(false);}"
            + "setInterval(()=>{loadOrders(true);},3500);"
            + "async function loadMenu(){const r=await fetch('/api/menu');const d=await r.json();MENU=d.menu||[];MEAL_DRINKS=d.mealDrinks||[];"
            + "document.getElementById('storeTitle').innerText='🌿 '+(d.storeName||'POS')+' (副機)';"
            + "CATS=[...new Set(MENU.map(x=>x.cat))];if(!curCat&&CATS.length)curCat=CATS[0];renderCats();renderGrid();}"
            + "function renderCats(){document.getElementById('cats').innerHTML=CATS.map(c=>`<button class='cat ${c===curCat?'act':''}' onclick='curCat=\"${c}\";renderCats();renderGrid()'>${c}</button>`).join('');}"
            + "function renderGrid(){document.getElementById('grid').innerHTML=MENU.filter(x=>x.cat===curCat).map(x=>`<button class='item' onclick='openItem(${x.id})'><b>${x.name}</b><span>$${x.price}</span></button>`).join('');}"
            + "function openItem(id){curItem=MENU.find(x=>x.id===id);if(!curItem)return;"
            + "selChoice=(curItem.choices&&curItem.choices.length)?curItem.choices[0]:'';"
            + "selSweet=curItem.isDrink?(curItem.fixedSweet?'▲甜度固定':'5分半糖'):'無糖';selIce=curItem.isDrink?'8分少冰':'3分微冰';"
            + "selAddons=[];const mdGrps=[...new Set(MEAL_DRINKS.map(x=>x.group))];selMdGroup=mdGrps[0]||'冷壓萃茶';"
            + "const defMd=MEAL_DRINKS.find(x=>x.name==='毛尖綠茶')||MEAL_DRINKS[0];selMdName=defMd?defMd.name:'毛尖綠茶';selMdDiff=defMd?defMd.diffPrice:0;"
            + "document.getElementById('mName').innerText=curItem.name+' ($'+curItem.price+')';document.getElementById('mNote').value='';renderModalOpts();document.getElementById('modal').style.display='flex';}"
            + "function toggleAddon(idx){const a=curItem.addons[idx];if(!a)return;const pos=selAddons.findIndex(x=>x.name===a.name);if(pos>=0)selAddons.splice(pos,1);else selAddons.push(a);renderModalOpts();}"
            + "function selectMealDrink(idx){const list=MEAL_DRINKS.filter(x=>x.group===selMdGroup);const md=list[idx];if(!md)return;selMdName=md.name;selMdDiff=md.diffPrice;if(md.fixedSweet)selSweet='▲甜度固定';else if(selSweet==='▲甜度固定')selSweet='無糖';if(md.coldOnly&&selIce==='熱飲')selIce='3分微冰';renderModalOpts();}"
            + "function calcModalPrice(){let p=curItem?curItem.price:0;selAddons.forEach(a=>p+=a.price);if(curItem&&curItem.hasFreeTea&&selMdName!=='不需附茶')p+=selMdDiff;return p;}"
            + "function renderModalOpts(){let h='';"
            + "if(curItem.choices&&curItem.choices.length){h+='<div style=\"margin-top:6px;color:#cbd5e1;font-size:13px\">選項：</div><div class=\"chips\">'+curItem.choices.map(c=>`<button class='chip ${selChoice===c?'sel':''}' onclick='selChoice=\"${c}\";renderModalOpts()'>${c}</button>`).join('')+'</div>';}"
            + "if(curItem.addons&&curItem.addons.length){h+='<div style=\"margin-top:6px;color:#fcd34d;font-size:13px\">➕ 附加選項 (可複選)：</div><div class=\"chips\">'+curItem.addons.map((a,i)=>{const on=selAddons.some(x=>x.name===a.name);return `<button class='chip ${on?'sel':''}' onclick='toggleAddon(${i})'>${a.name} +$${a.price}</button>`;}).join('')+'</div>';}"
            + "if(curItem.hasFreeTea&&MEAL_DRINKS.length){const grps=[...new Set(MEAL_DRINKS.map(x=>x.group))];const list=MEAL_DRINKS.filter(x=>x.group===selMdGroup);"
            + "h+='<div style=\"margin-top:6px;color:#6ee7b7;font-size:13px\">🍵 隨餐附飲 / 換購：</div><div class=\"chips\">'+grps.map(g=>`<button class='chip ${selMdGroup===g?'sel':''}' onclick='selMdGroup=\"${g}\";renderModalOpts()'>${g}</button>`).join('')+'</div>';"
            + "h+='<div class=\"chips\">'+list.map((d,i)=>`<button class='chip ${selMdName===d.name?'sel':''}' onclick='selectMealDrink(${i})'>${d.name}${d.diffPrice>0?' +$'+d.diffPrice:''}</button>`).join('')+'</div>';}"
            + "if(curItem.isDrink||(curItem.hasFreeTea&&selMdName!=='不需附茶')){const sw=['無糖','1分微糖','3分微糖','5分半糖','全糖'];const ic=['去冰','3分微冰','8分少冰','正常冰','熱飲'];"
            + "const mdObj=curItem.hasFreeTea?MEAL_DRINKS.find(x=>x.name===selMdName):curItem;const isFix=mdObj&&mdObj.fixedSweet;const isCold=mdObj&&mdObj.coldOnly;"
            + "if(!isFix)h+='<div style=\"margin-top:6px;color:#cbd5e1;font-size:13px\">甜度：</div><div class=\"chips\">'+sw.map(s=>`<button class='chip ${selSweet===s?'sel':''}' onclick='selSweet=\"${s}\";renderModalOpts()'>${s}</button>`).join('')+'</div>';"
            + "else h+='<div style=\"margin-top:4px;color:#fbbf24;font-size:12px\">▲ 甜度固定</div>';"
            + "h+='<div style=\"margin-top:6px;color:#cbd5e1;font-size:13px\">冰量：</div><div class=\"chips\">'+ic.filter(i=>!isCold||i!=='熱飲').map(i=>`<button class='chip ${selIce===i?'sel':''}' onclick='selIce=\"${i}\";renderModalOpts()'>${i}</button>`).join('')+'</div>';}"
            + "document.getElementById('mOpts').innerHTML=h;document.getElementById('btnConfirmModal').innerText='加入點菜單 ($'+calcModalPrice()+')';}"
            + "function closeModal(){document.getElementById('modal').style.display='none';}"
            + "function confirmModal(){const unit=calcModalPrice();cart.push({name:curItem.name,qty:1,unitPrice:unit,choice:selChoice,sweet:selSweet,ice:selIce,mealDrinkName:curItem.hasFreeTea?selMdName:'',mealDrinkDiff:curItem.hasFreeTea?selMdDiff:0,mealDrinkSweet:selSweet,mealDrinkIce:selIce,addons:[...selAddons],note:document.getElementById('mNote').value.trim()});closeModal();renderCart();}"
            + "function renderCart(){let sum=0;document.getElementById('clist').innerHTML=cart.map((c,i)=>{sum+=c.unitPrice*c.qty;"
            + "const adTxt=(c.addons||[]).map(a=>'+'+a.name+'($'+a.price+')').join(' / ');"
            + "const mdTxt=c.mealDrinkName?(c.mealDrinkName==='不需附茶'?'不需附茶':'附:'+c.mealDrinkName+'('+c.mealDrinkSweet+'/'+c.mealDrinkIce+')'+(c.mealDrinkDiff>0?'(+$'+c.mealDrinkDiff+')':'')):'';"
            + "const drTxt=(!c.mealDrinkName&&c.sweet)?(c.sweet+'/'+c.ice):'';"
            + "return `<div class='crow'><div style='display:flex;justify-content:space-between'><b>${i+1}. ${c.name} ×${c.qty}</b><span style='color:#fbbf24'>$${c.unitPrice*c.qty}</span></div>"
            + "<div style='font-size:12px;color:#93c5fd'>${[c.choice,mdTxt,drTxt,adTxt,c.note].filter(Boolean).join(' / ')}</div>"
            + "<div style='margin-top:4px;display:flex;gap:6px'><button class='chip' onclick='cart[${i}].qty=Math.max(1,cart[${i}].qty-1);renderCart()'>-</button>"
            + "<button class='chip' onclick='cart[${i}].qty++;renderCart()'>+</button>"
            + "<button class='chip' style='color:#fca5a5' onclick='cart.splice(${i},1);renderCart()'>刪除</button></div></div>`;}).join('');"
            + "document.getElementById('btnSend').innerText='🚀 送單至主機 ($'+sum+')';}"
            + "async function submitOrder(){if(!cart.length)return alert('請先點餐');const btn=document.getElementById('btnSend');btn.disabled=true;btn.innerText='⏳ 送單中...';"
            + "try{const r=await fetch('/api/order',{method:'POST',headers:{'Content-Type':'application/json'},"
            + "body:JSON.stringify({table:document.getElementById('tblSel').value,note:document.getElementById('ordNote').value.trim(),items:cart})});"
            + "const d=await r.json();if(d.ok){alert('✅ 已送單至主機！');cart=[];document.getElementById('ordNote').value='';renderCart();loadOrders(false);}else{alert('❌ '+(d.error||'送單失敗'));renderCart();}}"
            + "catch(e){alert('❌ 連線主機失敗：'+e.message);renderCart();}finally{btn.disabled=false;}}"
            + "const qp=new URLSearchParams(location.search);const qt=qp.get('table');if(qt){const sel=document.getElementById('tblSel');if(sel){for(let o of sel.options){if(o.value===qt||o.text===qt){sel.value=o.value;break;}}}}"
            + "loadMenu();loadOrders(false);"
            + "</script></body></html>";
    }
}
