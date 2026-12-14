-keep class cc.noharry.agent.runtime.android.AndroidRuntimeKt { *; }
-keep class cc.noharry.agent.runtime.android.AndroidAgentRuntime { *; }
# The session log's driver on the platform's SQLite, which agent-runtime finds by name on ART.
-keep class cc.noharry.agent.runtime.android.log.AndroidLogStorageFactory { <init>(); }
