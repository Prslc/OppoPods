package moe.chenxy.oppopods.hook

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.xzakota.hyper.notification.focus.FocusNotification
import moe.chenxy.oppopods.pods.DeviceProfileStore
import moe.chenxy.oppopods.pods.PodImageSlot
import moe.chenxy.oppopods.utils.BatteryIconRes
import moe.chenxy.oppopods.utils.FocusIslandUtil
import moe.chenxy.oppopods.utils.SystemApisUtils
import moe.chenxy.oppopods.utils.SystemApisUtils.cancelAsUser
import moe.chenxy.oppopods.utils.SystemApisUtils.notifyAsUser
import moe.chenxy.oppopods.utils.miuiStrongToast.data.BatteryParams
import moe.chenxy.oppopods.utils.miuiStrongToast.data.NotificationSettings
import moe.chenxy.oppopods.utils.miuiStrongToast.data.OppoPodsAction
import moe.chenxy.oppopods.utils.miuiStrongToast.data.OppoPodsPrefsKey
import moe.chenxy.oppopods.utils.miuiStrongToast.data.PodParams
import moe.chenxy.oppopods.R

@SuppressLint("MissingPermission")
object MiBluetoothToastHook : HookContext() {
    private const val NOTIFICATION_ID = 10003
    private const val NOTIFICATION_TAG_PREFIX = "BTHeadset"
    private const val LEGACY_ISLAND_NOTIFICATION_TAG_PREFIX = "BTHeadsetIsland"
    private const val CONNECTION_CHANNEL_ID = "oppopods_connection_notification"
    private const val CONNECTION_CHANNEL_NAME = "OppoPods"
    private const val PENDING_INTENT_FLAGS =
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    // ANC 模式本地缓存，用于循环切换和状态同步（1=关 2=降噪 3=通透 4=自适应）
    // 通过接收 ACTION_PODS_ANC_CHANGED 广播与 RfcommController 保持同步
    private var localAncMode = 1
    // 每个地址最近一次有效电量（左/右/盒），部件断开或盒子取出后通知仍显示上次值
    private val knownBatteries = mutableMapOf<String, Array<PodParams?>>()
    private val notificationReceiverLock = Any()
    private var notificationReceiver: BroadcastReceiver? = null
    private var notificationReceiverContext: Context? = null

    private data class ConnectionNotificationState(
        val title: String,
        val battery: BatteryParams,
        val displayedBattery: BatteryParams,
        val showAsIsland: Boolean,
        val rfcommConnected: Boolean,
        val colorId: Int,
        val ancMode: Int,
        val confirmedAncMode: Int?,
        val adaptiveVisible: Boolean,
    )

    override fun onHook() {
        var notificationSettings = NotificationSettings.fromPrefs(prefs)
        val postedNotifications = mutableMapOf<String, ConnectionNotificationState>()
        var lastNotificationDevice: BluetoothDevice? = null
        val confirmedModes = mutableMapOf<String, Int>()

        fun notificationTag(address: String): String {
            return "$NOTIFICATION_TAG_PREFIX$address"
        }

        fun legacyIslandNotificationTag(address: String): String {
            return "$LEGACY_ISLAND_NOTIFICATION_TAG_PREFIX$address"
        }

        fun cancelNotificationByTag(notificationManager: NotificationManager, tag: String) {
            notificationManager.cancelAsUser(
                tag,
                NOTIFICATION_ID,
                SystemApisUtils.getUserAllUserHandle()
            )
        }

        fun cancelAllPodsNotifications(context: Context) {
            try {
                val notificationManager = context.getSystemService("notification") as NotificationManager
                notificationManager.activeNotifications
                    .filter {
                        it.id == NOTIFICATION_ID &&
                            (it.tag?.startsWith(NOTIFICATION_TAG_PREFIX) == true ||
                                it.tag?.startsWith(LEGACY_ISLAND_NOTIFICATION_TAG_PREFIX) == true)
                    }
                    .mapNotNull { it.tag }
                    .forEach { cancelNotificationByTag(notificationManager, it) }
                postedNotifications.clear()
                knownBatteries.clear()
                confirmedModes.clear()
                lastNotificationDevice = null
            } catch (e: Exception) {
                Log.e("OppoPods", "Failed to cancel active Pod Notifications!", e)
            }
        }

        fun cachedNotificationSettings(context: Context): NotificationSettings? {
            return context.getSharedPreferences(
                OppoPodsPrefsKey.NOTIFICATION_SETTINGS_CACHE_PREFS_NAME,
                Context.MODE_PRIVATE
            ).let { NotificationSettings.fromPrefsOrNull(it) }
        }

        fun cacheNotificationSettings(context: Context, settings: NotificationSettings) {
            settings.withUpdatedAtIfMissing().writeToPrefs(
                context.getSharedPreferences(
                    OppoPodsPrefsKey.NOTIFICATION_SETTINGS_CACHE_PREFS_NAME,
                    Context.MODE_PRIVATE
                )
            )
        }

        fun loadNotificationSettings(context: Context): NotificationSettings {
            reloadRemotePrefs()
            val remoteSettings = NotificationSettings.fromPrefs(prefs)
            if (
                remoteSettings.updatedAt == 0L &&
                prefs.contains(OppoPodsPrefsKey.SHOW_CONNECTION_NOTIFICATION) &&
                !remoteSettings.showConnectionNotification
            ) {
                return remoteSettings
            }
            return NotificationSettings.newerOf(remoteSettings, cachedNotificationSettings(context))
        }

        fun effectiveNotificationSettings(
            intent: Intent? = null,
            context: Context? = null
        ): NotificationSettings {
            val intentSettings = NotificationSettings.fromIntent(intent, notificationSettings)
            return NotificationSettings.newerOf(
                intentSettings,
                context?.let { cachedNotificationSettings(it) }
            )
        }

        fun syncNotificationSettings(context: Context, intent: Intent) {
            notificationSettings = NotificationSettings.fromIntent(intent, notificationSettings)
                .withUpdatedAtIfMissing()
            cacheNotificationSettings(context, notificationSettings)
            Log.d(
                "OppoPods",
                "Notification settings synced in MiBluetooth: batteryIsland=${notificationSettings.showConnectionBatteryIsland}, popup=${notificationSettings.showConnectionPopup}, popupDismiss=${notificationSettings.connectionPopupDismissSeconds}s, show=${notificationSettings.showConnectionNotification}, island=${notificationSettings.notificationIslandStyle}, updatedAt=${notificationSettings.updatedAt}"
            )
        }

        fun deleteIntent(context: Context, bluetoothDevice: BluetoothDevice): PendingIntent? {
            val intent = Intent("com.android.bluetooth.headset.notification.cancle").apply {
                setPackage("com.android.bluetooth")
                putExtra("android.bluetooth.device.extra.DEVICE", bluetoothDevice)
            }
            return PendingIntent.getBroadcast(context, 0, intent, PENDING_INTENT_FLAGS)
        }

        fun createPodsNotification(
            bluetoothDevice: BluetoothDevice?,
            context: Context,
            batteryParams: BatteryParams,
            showNotificationAsIsland: Boolean,
            rfcommConnected: Boolean,
            colorId: Int
        ) {
            val miheadset_notification_Box = context.resources.getIdentifier("miheadset_notification_Box", "string", "com.xiaomi.bluetooth")
            val miheadset_notification_LeftEar = context.resources.getIdentifier("miheadset_notification_LeftEar", "string", "com.xiaomi.bluetooth")
            val miheadset_notification_RightEar = context.resources.getIdentifier("miheadset_notification_RightEar", "string", "com.xiaomi.bluetooth")
            val system_notification_accent_color = context.resources.getIdentifier("system_notification_accent_color", "color", "android")
            if (bluetoothDevice == null) {
                Log.e("OppoPods", "createPodsNotification: btDevice null")
                return
            }
            try {
                val address: String = bluetoothDevice.address
                var alias: String? = bluetoothDevice.alias
                if (alias?.isEmpty() == true) {
                    alias = bluetoothDevice.name
                }
                val notificationTitle = if (rfcommConnected) {
                    alias ?: ""
                } else {
                    "${alias ?: ""}（已断开）"
                }
                val batteryCache = knownBatteries.getOrPut(address) { arrayOfNulls(3) }
                fun displayBattery(index: Int, pod: PodParams?): PodParams? {
                    if (pod != null && (pod.isConnected || pod.battery > 0)) {
                        batteryCache[index] = pod.copy()
                        return pod
                    }
                    return batteryCache[index]
                }
                val displayLeft = displayBattery(0, batteryParams.left)
                val displayRight = displayBattery(1, batteryParams.right)
                val displayCase = displayBattery(2, batteryParams.case)

                val caseBattStr = if (batteryParams.case != null && batteryParams.case!!.isConnected)
                    "${context.resources.getString(miheadset_notification_Box)}：${batteryParams.case!!.battery} %" +
                            "${if (batteryParams.case!!.isCharging) " ⚡" else ""}\n"
                else ""
                val leftEar = if (batteryParams.left != null && batteryParams.left!!.isConnected)
                    "${context.resources.getString(miheadset_notification_LeftEar)}：${batteryParams.left!!.battery} %" +
                        (if (batteryParams.left!!.isCharging) " ⚡" else "")
                else ""
                val leftToRight = if (batteryParams.left?.isConnected == true && batteryParams.right?.isConnected == true) " | " else ""
                val rightEar = if (batteryParams.right != null && batteryParams.right!!.isConnected)
                    "$leftToRight${context.resources.getString(miheadset_notification_RightEar)}：${batteryParams.right!!.battery} %" +
                        (if (batteryParams.right!!.isCharging) " ⚡" else "")
                else ""

                val contentText: String = caseBattStr + leftEar + rightEar
                val adaptiveVisible = runCatching {
                    DeviceProfileStore.resolveProfile(context, prefs)
                }.getOrNull()?.adaptiveVisible == true
                val state = ConnectionNotificationState(
                    title = notificationTitle,
                    battery = BatteryParams(
                        batteryParams.left?.copy(rawStatus = 0),
                        batteryParams.right?.copy(rawStatus = 0),
                        batteryParams.case?.copy(rawStatus = 0),
                    ),
                    displayedBattery = BatteryParams(
                        displayLeft?.copy(rawStatus = 0),
                        displayRight?.copy(rawStatus = 0),
                        displayCase?.copy(rawStatus = 0),
                    ),
                    showAsIsland = showNotificationAsIsland,
                    rfcommConnected = rfcommConnected,
                    colorId = colorId,
                    ancMode = localAncMode,
                    confirmedAncMode = confirmedModes[address],
                    adaptiveVisible = adaptiveVisible,
                )
                val previousState = postedNotifications[address]
                if (state == previousState) return

                val notificationManager = context.getSystemService("notification") as NotificationManager
                val activeNotificationTag = notificationTag(address)
                cancelNotificationByTag(notificationManager, legacyIslandNotificationTag(address))
                if (previousState?.showAsIsland == true && !showNotificationAsIsland) {
                    cancelNotificationByTag(notificationManager, activeNotificationTag)
                    postedNotifications.remove(address)
                }
                notificationManager.createNotificationChannel(
                    NotificationChannel(
                        CONNECTION_CHANNEL_ID,
                        CONNECTION_CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        setSound(null, null)
                        setAllowBubbles(true)
                    }
                )
                val moduleContext = context.createPackageContext(
                    "moe.chenxy.oppopods", Context.CONTEXT_IGNORE_SECURITY
                )
                val moduleResources = moduleContext.resources
                // 按名字解析资源 ID，避免模块更新后资源 ID 移位导致跨进程取到错图；
                // release 的 resopt 会折叠资源名，查找失败时回退到编译期 R 常量。
                val boxId = moduleResources.getIdentifier("img_box", "drawable", "moe.chenxy.oppopods")
                    .takeIf { it != 0 } ?: R.drawable.img_box
                val boxBitmap = BitmapFactory.decodeResource(moduleResources, boxId)
                val headsetIcon = if (boxBitmap != null) {
                    Icon.createWithBitmap(boxBitmap)
                } else {
                    // 取图失败也不能让整条通知创建失败
                    Icon.createWithResource(context, android.R.drawable.stat_sys_data_bluetooth)
                }

                fun buildCustomViews(): Pair<RemoteViews, RemoteViews> {
                    val packageName = moduleContext.packageName
                    val big = RemoteViews(packageName, R.layout.notification_pods_big)
                    val small = RemoteViews(packageName, R.layout.notification_pods_small)
                    val segmentColor = moduleContext.getColor(R.color.notification_pods_segment_text)
                    val segmentSelectedColor =
                        moduleContext.getColor(R.color.notification_pods_segment_selected_text)

                    big.setTextViewText(R.id.tv_notification_device_name, notificationTitle)
                    small.setTextViewText(R.id.tv_notification_small_title, notificationTitle)
                    if (boxBitmap != null) {
                        big.setImageViewBitmap(R.id.iv_notification_device_icon, boxBitmap)
                        small.setImageViewBitmap(R.id.iv_notification_small_icon, boxBitmap)
                    }

                    fun bindBattery(
                        rowId: Int,
                        iconId: Int,
                        pctId: Int,
                        pod: PodParams?,
                        currentlyConnected: Boolean
                    ): Boolean {
                        val level = pod?.battery ?: 0
                        // Keep the last-known level visible after a part stops reporting
                        // (e.g. the case lid closes); only show "-" when no data exists.
                        val hasData = pod != null && (currentlyConnected || level > 0)
                        big.setViewVisibility(rowId, View.VISIBLE)
                        big.setTextViewText(pctId, if (hasData) "$level%" else "-")
                        val iconLevel = if (hasData) level else 100
                        val iconCharging = currentlyConnected && pod?.isCharging == true
                        big.setImageViewResource(
                            iconId,
                            BatteryIconRes.forLevel(iconLevel, iconCharging)
                        )
                        return hasData
                    }

                    val leftConnected = bindBattery(
                        R.id.row_notification_left,
                        R.id.iv_notification_left_battery,
                        R.id.tv_notification_left_pct,
                        displayLeft,
                        batteryParams.left?.isConnected == true
                    )
                    val rightConnected = bindBattery(
                        R.id.row_notification_right,
                        R.id.iv_notification_right_battery,
                        R.id.tv_notification_right_pct,
                        displayRight,
                        batteryParams.right?.isConnected == true
                    )
                    val caseConnected = bindBattery(
                        R.id.row_notification_case,
                        R.id.iv_notification_case_battery,
                        R.id.tv_notification_case_pct,
                        displayCase,
                        batteryParams.case?.isConnected == true
                    )

                    val stateParts = mutableListOf<String>()
                    if (leftConnected) stateParts +=
                        "${moduleContext.getString(R.string.connection_popup_left_ear)} ${displayLeft?.battery ?: 0}%"
                    if (rightConnected) stateParts +=
                        "${moduleContext.getString(R.string.connection_popup_right_ear)} ${displayRight?.battery ?: 0}%"
                    if (caseConnected) stateParts +=
                        "${moduleContext.getString(R.string.connection_popup_case)} ${displayCase?.battery ?: 0}%"
                    small.setTextViewText(
                        R.id.tv_notification_small_state,
                        stateParts.joinToString("  ")
                    )

                    big.setViewVisibility(
                        R.id.tv_notification_anc_adaptive,
                        if (adaptiveVisible) View.VISIBLE else View.GONE
                    )

                    val segments = mutableListOf<Pair<Int, Int>>()
                    segments += R.id.tv_notification_anc_transparency to 3
                    segments += R.id.tv_notification_anc_on to 2
                    segments += R.id.tv_notification_anc_off to 1
                    if (adaptiveVisible) segments += R.id.tv_notification_anc_adaptive to 4
                    for ((viewId, mode) in segments) {
                        if (state.ancMode == mode) {
                            big.setInt(
                                viewId,
                                "setBackgroundResource",
                                R.drawable.notification_pods_segment_selected
                            )
                            big.setTextColor(viewId, segmentSelectedColor)
                        } else {
                            big.setInt(viewId, "setBackgroundColor", android.graphics.Color.TRANSPARENT)
                            big.setTextColor(viewId, segmentColor)
                        }
                        val intent = Intent(OppoPodsAction.ACTION_ANC_SELECT).apply {
                            setPackage("com.android.bluetooth")
                            putExtra("status", mode)
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        }
                        big.setOnClickPendingIntent(
                            viewId,
                            PendingIntent.getBroadcast(
                                context,
                                300 + mode,
                                intent,
                                PENDING_INTENT_FLAGS
                            )
                        )
                    }

                    return small to big
                }
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    0,
                    Intent("chen.action.oppopods.show_pods_ui").apply {
                        setClassName("moe.chenxy.oppopods", "moe.chenxy.oppopods.PopupActivity")
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val focusExtras = if (showNotificationAsIsland) FocusNotification.buildV3 {
                    val leftIcon = FocusIslandUtil.loadEarbudIcon(
                        context, moduleContext, PodImageSlot.ISLAND_LEFT, colorId
                    )
                    val rightIcon = FocusIslandUtil.loadEarbudIcon(
                        context, moduleContext, PodImageSlot.ISLAND_RIGHT, colorId
                    )
                    val leftPic = leftIcon?.let { createPicture("key_left", it) }
                    val rightPic = rightIcon?.let { createPicture("key_right", it) }
                    val headerPic = (if (batteryParams.left?.isConnected == true) leftPic else rightPic)
                        ?: leftPic ?: rightPic ?: createPicture("key_headset", headsetIcon)
                    val leftBattery = displayLeft?.battery?.takeIf { rfcommConnected && it in 0..100 }
                    val rightBattery = displayRight?.battery?.takeIf { rfcommConnected && it in 0..100 }
                    enableFloat = true
                    ticker = notificationTitle
                    updatable = true

                    iconTextInfo {
                        animIconInfo{
                            type = 0
                            src = headerPic
                        }
                        title = notificationTitle
                        content = contentText
                    }

                    island {
                        islandProperty = 1
                        bigIslandArea {
                            imageTextInfoLeft {
                                type = 1
                                picInfo {
                                    type = 1
                                    pic = leftPic ?: headerPic
                                }
                                textInfo {
                                    frontTitle = "L"
                                    title = leftBattery?.let { "$it%" } ?: "—"
                                }
                            }
                            imageTextInfoRight {
                                type = 2
                                if (rightPic != null) {
                                    picInfo {
                                        type = 1
                                        pic = rightPic
                                    }
                                }
                                textInfo {
                                    frontTitle = "R"
                                    title = rightBattery?.let { "$it%" } ?: "—"
                                }
                            }
                        }
                    }
                    if (rfcommConnected) {
                        textButton {
                            val modes = listOf(
                                2 to R.string.noise_cancellation_title,
                                3 to R.string.transparency_title,
                                1 to R.string.off,
                            )
                            for ((mode, labelRes) in modes) {
                                val label = moduleContext.getString(labelRes)
                                val selectMode = Intent(OppoPodsAction.ACTION_ANC_SELECT).apply {
                                    setPackage("com.android.bluetooth")
                                    setIdentifier(activeNotificationTag)
                                    putExtra("address", address)
                                    putExtra("status", mode)
                                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                                }
                                val pending = PendingIntent.getBroadcast(
                                    context, mode, selectMode, PENDING_INTENT_FLAGS
                                )
                                val button = Notification.Action.Builder(null, label, pending).build()
                                addActionInfo {
                                    action = createAction("anc_mode_$mode", button)
                                    actionTitle = label
                                    clickWithCollapse = false
                                    if (mode == state.confirmedAncMode) {
                                        actionBgColor = "#0B6BD6"
                                        actionBgColorDark = actionBgColor
                                        actionTitleColor = "#FFFFFF"
                                        actionTitleColorDark = actionTitleColor
                                    }
                                }
                            }
                        }
                    }
                } else null
                // AOD 息屏显示：左右耳电量拼合后注入 aodTitle
                if (focusExtras != null) {
                    val aodParts = mutableListOf<String>()
                    if (batteryParams.left?.isConnected == true)
                        aodParts.add("L ${displayLeft?.battery ?: 0}%")
                    if (batteryParams.right?.isConnected == true)
                        aodParts.add("R ${displayRight?.battery ?: 0}%")
                    val aodTitle = aodParts.joinToString(" | ")
                    try {
                        val json = org.json.JSONObject(focusExtras.getString("miui.focus.param") ?: "{}")
                        val pv2 = json.optJSONObject("param_v2") ?: org.json.JSONObject()
                        pv2.put("aodTitle", aodTitle)
                        val picture = pv2.optJSONObject("iconTextInfo")
                            ?.optJSONObject("animIconInfo")
                            ?.optString("src")
                        pv2.put("aodPic", picture)
                        json.put("param_v2", pv2)
                        focusExtras.putString("miui.focus.param", json.toString())
                    } catch (_: Exception) {}
                }
                val customViews = try {
                    buildCustomViews()
                } catch (e: Resources.NotFoundException) {
                    Log.w("OppoPods", "Notification artwork resources unavailable", e)
                    null
                }
                val builder = Notification.Builder(context, CONNECTION_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setWhen(0L)
                    .setTicker(notificationTitle)
                    // HyperOS excludes ongoing notifications from lock-screen wakeups.
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setContentTitle(notificationTitle)
                    .setContentText(contentText)
                    .setContentIntent(pendingIntent)
                    .setDeleteIntent(deleteIntent(context, bluetoothDevice))
                    .setColor(context.getColor(system_notification_accent_color))
                    .apply { focusExtras?.let { addExtras(it) } }
                    .addExtras(Bundle().apply {
                        putString("android.substName", moduleContext.getString(R.string.app_name))
                        // HyperOS checks this extra before waking the screen for a notification.
                        putBoolean("miui.focus.enableAlert", false)
                    })
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                if (customViews != null) {
                    builder.setStyle(Notification.DecoratedCustomViewStyle())
                        .setCustomContentView(customViews.first)
                        .setCustomBigContentView(customViews.second)
                }
                notificationManager.notifyAsUser(
                    activeNotificationTag,
                    NOTIFICATION_ID,
                    builder.build(),
                    SystemApisUtils.getUserAllUserHandle()
                )
                postedNotifications[address] = state
                lastNotificationDevice = bluetoothDevice
            } catch (e: Exception) {
                Log.e("OppoPods", "Failed to create Pod Notification", e)
            }
        }

        fun cancelNotification(bluetoothDevice: BluetoothDevice, context: Context) {
            try {
                val address = bluetoothDevice.address
                if (address.isNotEmpty()) {
                    val notificationManager = context.getSystemService("notification") as NotificationManager
                    cancelNotificationByTag(notificationManager, notificationTag(address))
                    cancelNotificationByTag(notificationManager, legacyIslandNotificationTag(address))
                    postedNotifications.remove(address)
                    knownBatteries.remove(address)
                    confirmedModes.remove(address)
                    if (lastNotificationDevice?.address == address) lastNotificationDevice = null
                }
            } catch (e: Exception) {
                Log.e("OppoPods", "Failed to cancel Pod Notification!", e)
            }
        }


        fun registerNotificationReceiver(baseContext: Context) = synchronized(notificationReceiverLock) {
            if (notificationReceiver != null) return@synchronized
            val context = baseContext.applicationContext ?: baseContext
            notificationSettings = loadNotificationSettings(context)
            cacheNotificationSettings(context, notificationSettings)
            if (!notificationSettings.showConnectionNotification) {
                cancelAllPodsNotifications(context)
            }

            val broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(p0: Context?, p1: Intent?) {
                    if (p1?.action == "chen.action.oppopods.sendstrongtoast") {
                        val settings = effectiveNotificationSettings(p1, context)
                        if (!settings.showConnectionBatteryIsland) {
                            Log.d("OppoPods", "Temporary battery island suppressed by settings")
                            return
                        }
                        if (settings.showNotificationAsIsland) {
                            Log.d("OppoPods", "Connection notification already provides the battery island")
                            return
                        }
                        val batteryParams = p1.getParcelableExtra(
                            "batteryParams",
                            BatteryParams::class.java
                        ) ?: return
                        FocusIslandUtil.showBatteryIsland(
                            context,
                            batteryParams,
                            p1.getIntExtra(OppoPodsAction.EXTRA_COLOR_ID, -1)
                        )
                    } else if (p1?.action == "chen.action.oppopods.updatepodsnotification") {
                        val batteryParams = p1.getParcelableExtra("batteryParams", BatteryParams::class.java)
                        val device = p1.getParcelableExtra("device", BluetoothDevice::class.java)
                        val settings = effectiveNotificationSettings(p1, context)
                        if (settings.showConnectionNotification && batteryParams != null) {
                            createPodsNotification(
                                device,
                                context,
                                batteryParams,
                                settings.showNotificationAsIsland,
                                p1.getBooleanExtra(OppoPodsAction.EXTRA_RFCOMM_CONNECTED, true),
                                p1.getIntExtra(OppoPodsAction.EXTRA_COLOR_ID, -1)
                            )
                        } else if (device != null) {
                            cancelNotification(device, context)
                        } else {
                            cancelAllPodsNotifications(context)
                        }
                    } else if (p1?.action == "chen.action.oppopods.cancelpodsnotification") {
                        val device = p1.getParcelableExtra(
                            "device",
                            BluetoothDevice::class.java
                        ) ?: return
                        cancelNotification(device, context)
                    } else if (p1?.action == OppoPodsAction.ACTION_PODS_ANC_CHANGED) {
                        val mode = p1.getIntExtra("status", 0)
                        val address = p1.getStringExtra("address") ?: return
                        if (mode !in 1..4) return
                        localAncMode = mode
                        if (confirmedModes.put(address, mode) == mode) return
                        val lastDevice = lastNotificationDevice
                        val lastPosted = postedNotifications[address]
                        if (lastDevice?.address == address && lastPosted != null) {
                            createPodsNotification(
                                lastDevice,
                                context,
                                lastPosted.battery,
                                lastPosted.showAsIsland,
                                lastPosted.rfcommConnected,
                                lastPosted.colorId
                            )
                        }
                    } else if (p1?.action == OppoPodsAction.ACTION_NOTIFICATION_SETTINGS_CHANGED) {
                        syncNotificationSettings(context, p1)
                        val lastDevice = lastNotificationDevice
                        val lastPosted = lastDevice?.address?.let(postedNotifications::get)
                        if (!notificationSettings.showConnectionNotification) {
                            if (lastDevice != null) {
                                cancelNotification(lastDevice, context)
                            } else {
                                cancelAllPodsNotifications(context)
                            }
                        } else if (lastDevice != null && lastPosted != null) {
                            createPodsNotification(
                                lastDevice,
                                context,
                                lastPosted.battery,
                                notificationSettings.showNotificationAsIsland,
                                lastPosted.rfcommConnected,
                                lastPosted.colorId
                            )
                        }
                    } else if (p1?.action == OppoPodsAction.ACTION_CYCLE_ANC) {
                        // 循环切换降噪模式：按当前机型的 adaptiveVisible 决定是否经过自适应档。
                        val profile = runCatching {
                            DeviceProfileStore.resolveProfile(context, prefs)
                        }.getOrNull()
                        val adaptiveEnabled = profile?.adaptiveVisible == true
                        localAncMode = when (localAncMode) {
                            2 -> if (adaptiveEnabled) 4 else 3  // NC → Adaptive（若启用）或 Transparency
                            4 -> 3  // Adaptive → Transparency
                            3 -> 1  // Transparency → OFF
                            else -> 2  // OFF → NC
                        }
                        Intent(OppoPodsAction.ACTION_ANC_SELECT).apply {
                            setPackage("com.android.bluetooth")
                            putExtra("status", localAncMode)
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                            p0?.sendBroadcast(this)
                        }
                    }
                }
            }

            val intentFilter = IntentFilter("chen.action.oppopods.sendstrongtoast")
            intentFilter.addAction("chen.action.oppopods.updatepodsnotification")
            intentFilter.addAction("chen.action.oppopods.cancelpodsnotification")
            intentFilter.addAction(OppoPodsAction.ACTION_CYCLE_ANC)
            // 监听耳机实际 ANC 状态变更广播，保持 localAncMode 与 RfcommController 同步
            intentFilter.addAction(OppoPodsAction.ACTION_PODS_ANC_CHANGED)
            intentFilter.addAction(OppoPodsAction.ACTION_NOTIFICATION_SETTINGS_CHANGED)
            context.registerReceiver(broadcastReceiver, intentFilter,
                Context.RECEIVER_EXPORTED)
            notificationReceiver = broadcastReceiver
            notificationReceiverContext = context
        }

        hookConstructorAfter(findConstructorByParamCount("com.android.bluetooth.ble.app.MiuiBluetoothNotification", 2)) {
            val context = getObjectField(instance, "mContext") as Context
            registerNotificationReceiver(context)
        }

        // 模块热重载后 MiuiBluetoothNotification 已经构造过，不会再触发构造函数回调；
        // 此时直接沿用应用上下文注册接收器，否则模块更新后通知与超级岛会永久失效。
        currentApplicationContext()?.let { registerNotificationReceiver(it) }
    }

    private fun currentApplicationContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    override fun onHotReloading() = synchronized(notificationReceiverLock) {
        notificationReceiver?.let { receiver ->
            runCatching { notificationReceiverContext?.unregisterReceiver(receiver) }
                .onFailure { Log.w("OppoPods", "Failed to unregister notification receiver", it) }
        }
        notificationReceiver = null
        notificationReceiverContext = null
    }
}
