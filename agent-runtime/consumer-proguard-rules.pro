-keep class cc.noharry.agent.runtime.DefaultAgentRuntime { *; }
-keep class cc.noharry.agent.runtime.RuntimeConfig { *; }
-keepclassmembers class cc.noharry.agent.runtime.** {
    public static ** Companion;
}
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature
