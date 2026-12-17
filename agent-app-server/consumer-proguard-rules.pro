# QuickJS (app.cash.zipline) is optional for hosts that opt into script execution.
-dontwarn app.cash.zipline.**

# A library may declare a plugin in its manifest (PluginDiscovery), which the server instantiates by class name:
# keep every canonical AppServerPlugin implementation name, Kotlin object INSTANCE, and no-arg constructor under R8.
-keep class * implements cc.noharry.agent.appserver.plugin.AppServerPlugin {
    public static ** INSTANCE;
    public <init>();
}
