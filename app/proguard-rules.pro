# Reflection is used only for hidden Android framework APIs (WindowManagerGlobal, BluetoothA2dp)
# and shell-launched DebloatDaemon. Activities, services, receivers and custom views in layouts
# are kept by the rules generated from the manifest and layouts.

# DebloatDaemon is started from the shell with app_process (nothing in the app references main), so keep it.
-keep class com.bhuvan.velora.DebloatDaemon { public static void main(java.lang.String[]); }
