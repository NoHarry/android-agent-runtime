package cc.noharry.agent.models

/**
 * Built-in provider catalog covering all `@mariozechner/pi-ai` LLM providers plus all
 * `agent-app-models` services with strict host-scoped credential boundaries.
 */
object ModelProviderCatalog {
    val builtIn: List<ModelProviderSpec> by lazy {
        majorCloudProviders() +
            secondaryMajorProviders() +
            openAiCompatGlobalProviders() +
            chinaCoreProviders() +
            chinaTokenAndDeviceProviders() +
            enterpriseCloudProviders() +
            gatewayProviders() +
            subscriptionAndLocalProviders()
    }

    fun find(providerIdOrAlias: String): ModelProviderSpec? =
        builtIn.firstOrNull { it.matchesName(providerIdOrAlias) }

    private fun majorCloudProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "openai",
            displayName = "OpenAI",
            defaultApi = ModelApi.OPENAI_RESPONSES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://api.openai.com/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.openai.com/v1"),
            ),
            envVars = listOf("OPENAI_API_KEY"),
            aliases = setOf("responses", ModelApi.OPENAI_RESPONSES, ModelApi.OPENAI_COMPLETIONS),
        ),
        ModelProviderSpec(
            id = "anthropic",
            displayName = "Anthropic",
            defaultApi = ModelApi.ANTHROPIC_MESSAGES,
            endpoints = listOf(ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.anthropic.com/v1")),
            authScheme = ProviderAuthScheme.ANTHROPIC_API_KEY,
            envVars = listOf("ANTHROPIC_API_KEY", "ANTHROPIC_OAUTH_TOKEN", "ANTHROPIC_AUTH_TOKEN"),
            aliases = setOf(ModelApi.ANTHROPIC_MESSAGES),
        ),
        ModelProviderSpec(
            id = "google",
            displayName = "Google Gemini",
            defaultApi = ModelApi.GOOGLE_GENERATIVE_AI,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.GOOGLE_GENERATIVE_AI, "https://generativelanguage.googleapis.com/v1beta"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://generativelanguage.googleapis.com/v1beta/openai"),
            ),
            authScheme = ProviderAuthScheme.GOOGLE_API_KEY,
            envVars = listOf("GEMINI_API_KEY", "GOOGLE_API_KEY"),
            aliases = setOf("gemini", "google-ai-studio", "google-ai-ultra", ModelApi.GOOGLE_GENERATIVE_AI),
        ),
    )

    private fun secondaryMajorProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "deepseek",
            displayName = "DeepSeek",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.deepseek.com"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.deepseek.com/anthropic"),
            ),
            envVars = listOf("DEEPSEEK_API_KEY"),
        ),
        ModelProviderSpec(
            id = "xai",
            displayName = "xAI",
            defaultApi = ModelApi.OPENAI_RESPONSES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://api.x.ai/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.x.ai/v1"),
            ),
            envVars = listOf("XAI_API_KEY"),
        ),
        ModelProviderSpec(
            id = "mistral",
            displayName = "Mistral AI",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.mistral.ai/v1"),
                ProviderEndpointSpec(ModelApi.MISTRAL_CONVERSATIONS, "https://api.mistral.ai/v1"),
            ),
            envVars = listOf("MISTRAL_API_KEY"),
            aliases = setOf(ModelApi.MISTRAL_CONVERSATIONS),
        ),
    )

    private fun openAiCompatGlobalProviders(): List<ModelProviderSpec> = listOf(
        compatBearer("groq", "Groq", "https://api.groq.com/openai/v1", listOf("GROQ_API_KEY")),
        compatBearer("cerebras", "Cerebras", "https://api.cerebras.ai/v1", listOf("CEREBRAS_API_KEY")),
        compatBearer("huggingface", "Hugging Face", "https://router.huggingface.co/v1", listOf("HF_TOKEN", "HUGGINGFACE_API_KEY")),
        compatBearer("together", "Together AI", "https://api.together.ai/v1", listOf("TOGETHER_API_KEY")),
        compatBearer("baseten", "Baseten", "https://inference.baseten.co/v1", listOf("BASETEN_API_KEY")),
        compatBearer("nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", listOf("NVIDIA_API_KEY")),
        ModelProviderSpec(
            id = "meta",
            displayName = "Meta AI",
            defaultApi = ModelApi.OPENAI_RESPONSES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://api.meta.ai/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.meta.ai/v1"),
            ),
            envVars = listOf("META_API_KEY"),
        ),
        ModelProviderSpec(
            id = "fireworks",
            displayName = "Fireworks AI",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.fireworks.ai/inference/v1"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.fireworks.ai/inference"),
            ),
            envVars = listOf("FIREWORKS_API_KEY"),
        ),
        ModelProviderSpec(
            id = "openrouter",
            displayName = "OpenRouter",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://openrouter.ai/api/v1"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://openrouter.ai/api"),
            ),
            envVars = listOf("OPENROUTER_API_KEY"),
        ),
    )

    private fun chinaCoreProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "moonshotai",
            displayName = "Moonshot AI",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.moonshot.ai/v1", region = "global"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.moonshot.cn/v1", region = "cn"),
            ),
            envVars = listOf("MOONSHOT_API_KEY"),
            aliases = setOf("moonshot", "moonshotai-cn"),
        ),
        compatBearer("kimi-coding", "Kimi For Coding", "https://api.kimi.com/coding/v1", listOf("KIMI_API_KEY")),
        ModelProviderSpec(
            id = "zai",
            displayName = "Z.AI / Zhipu",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.z.ai/api/paas/v4", region = "global"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.z.ai/api/coding/paas/v4", region = "coding"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://open.bigmodel.cn/api/paas/v4", region = "cn"),
            ),
            envVars = listOf("ZAI_API_KEY", "ZHIPU_API_KEY"),
            aliases = setOf("zhipu"),
        ),
        compatBearer("zai-coding-cn", "Z.AI Coding (CN)", "https://open.bigmodel.cn/api/coding/paas/v4", listOf("ZAI_CODING_CN_API_KEY")),
        ModelProviderSpec(
            id = "dashscope",
            displayName = "Alibaba DashScope",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://dashscope.aliyuncs.com/compatible-mode/v1", region = "cn"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", region = "global"),
            ),
            envVars = listOf("DASHSCOPE_API_KEY"),
        ),
        compatBearer("volcengine", "Volcengine Ark", "https://ark.cn-beijing.volces.com/api/v3", listOf("ARK_API_KEY", "VOLCENGINE_API_KEY")),
    )

    private fun chinaTokenAndDeviceProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "minimax",
            displayName = "MiniMax",
            defaultApi = ModelApi.ANTHROPIC_MESSAGES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.minimax.io/anthropic", region = "global"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.minimax.io/v1", region = "global"),
            ),
            authScheme = ProviderAuthScheme.ANTHROPIC_API_KEY,
            envVars = listOf("MINIMAX_API_KEY"),
        ),
        ModelProviderSpec(
            id = "minimax-cn",
            displayName = "MiniMax (CN)",
            defaultApi = ModelApi.ANTHROPIC_MESSAGES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.minimaxi.com/anthropic", region = "cn"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.minimaxi.com/v1", region = "cn"),
            ),
            authScheme = ProviderAuthScheme.ANTHROPIC_API_KEY,
            envVars = listOf("MINIMAX_CN_API_KEY", "MINIMAX_API_KEY"),
        ),
        ModelProviderSpec(
            id = "siliconflow",
            displayName = "SiliconFlow",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.siliconflow.cn/v1", region = "cn"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.siliconflow.com/v1", region = "global"),
            ),
            envVars = listOf("SILICONFLOW_API_KEY"),
        ),
        compatBearer("ant-ling", "Ant Ling", "https://api.ant-ling.com/v1", listOf("ANT_LING_API_KEY")),
        compatBearer("xiaomi", "Xiaomi MiMo", "https://api.xiaomimimo.com/v1", listOf("XIAOMI_API_KEY")),
        compatBearer("xiaomi-token-plan-cn", "Xiaomi Token Plan (CN)", "https://token-plan-cn.xiaomimimo.com/v1", listOf("XIAOMI_TOKEN_PLAN_CN_API_KEY")),
        compatBearer("xiaomi-token-plan-ams", "Xiaomi Token Plan (AMS)", "https://token-plan-ams.xiaomimimo.com/v1", listOf("XIAOMI_TOKEN_PLAN_AMS_API_KEY")),
        compatBearer("xiaomi-token-plan-sgp", "Xiaomi Token Plan (SGP)", "https://token-plan-sgp.xiaomimimo.com/v1", listOf("XIAOMI_TOKEN_PLAN_SGP_API_KEY")),
        qwenTokenPlanProviders(),
    ) + qwenRegionalTokenPlans()

    private fun qwenTokenPlanProviders(): ModelProviderSpec = ModelProviderSpec(
        id = "qwen-token-plan",
        displayName = "Qwen Token Plan",
        defaultApi = ModelApi.OPENAI_COMPLETIONS,
        endpoints = listOf(ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://token-plan.maas.qwencloudapi.com/compatible-mode/v1", region = "global")),
        envVars = listOf("QWEN_TOKEN_PLAN_TEAM_API_KEY", "QWEN_TOKEN_PLAN_API_KEY"),
    )

    private fun qwenRegionalTokenPlans(): List<ModelProviderSpec> = listOf(
        compatBearer("qwen-token-plan-cn", "Qwen Token Plan (CN)", "https://token-plan.maas.qianwenaiapi.com/compatible-mode/v1", listOf("QWEN_TOKEN_PLAN_TEAM_CN_API_KEY", "QWEN_TOKEN_PLAN_CN_API_KEY")),
        compatBearer("qwen-token-plan-individual", "Qwen Token Plan Individual", "https://token-plan.maas.qwencloudapi.com/compatible-mode/v1", listOf("QWEN_TOKEN_PLAN_INDIVIDUAL_API_KEY", "QWEN_TOKEN_PLAN_API_KEY")),
        compatBearer("qwen-token-plan-individual-cn", "Qwen Token Plan Individual (CN)", "https://token-plan.maas.qianwenaiapi.com/compatible-mode/v1", listOf("QWEN_TOKEN_PLAN_INDIVIDUAL_CN_API_KEY", "QWEN_TOKEN_PLAN_CN_API_KEY")),
    )

    private fun enterpriseCloudProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "azure",
            displayName = "Azure OpenAI",
            defaultApi = ModelApi.AZURE_OPENAI_RESPONSES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.AZURE_OPENAI_RESPONSES, "https://openai.azure.com/openai/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://openai.azure.com/openai/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://openai.azure.com/openai/v1"),
            ),
            authScheme = ProviderAuthScheme.AZURE_API_KEY,
            envVars = listOf("AZURE_OPENAI_API_KEY"),
            aliases = setOf("azure-openai", "azure-openai-responses"),
            allowedHosts = setOf(".openai.azure.com", ".cognitiveservices.azure.com", ".services.ai.azure.com"),
        ),
        ModelProviderSpec(
            id = "amazon-bedrock",
            displayName = "Amazon Bedrock",
            defaultApi = ModelApi.BEDROCK_CONVERSE_STREAM,
            endpoints = listOf(ProviderEndpointSpec(ModelApi.BEDROCK_CONVERSE_STREAM, "https://bedrock-runtime.us-east-1.amazonaws.com", region = "us-east-1")),
            authScheme = ProviderAuthScheme.AWS_BEDROCK,
            envVars = listOf("AWS_BEARER_TOKEN_BEDROCK"),
            aliases = setOf("bedrock", ModelApi.BEDROCK_CONVERSE_STREAM),
        ),
        ModelProviderSpec(
            id = "google-vertex",
            displayName = "Google Vertex AI",
            defaultApi = ModelApi.GOOGLE_VERTEX,
            endpoints = listOf(ProviderEndpointSpec(ModelApi.GOOGLE_VERTEX, "https://aiplatform.googleapis.com/v1", region = "global")),
            authScheme = ProviderAuthScheme.GOOGLE_VERTEX,
            envVars = listOf("GOOGLE_CLOUD_API_KEY"),
            aliases = setOf("vertex"),
        ),
    )

    private fun gatewayProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "vercel-ai-gateway",
            displayName = "Vercel AI Gateway",
            defaultApi = ModelApi.ANTHROPIC_MESSAGES,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://ai-gateway.vercel.sh"),
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://ai-gateway.vercel.sh/v1"),
            ),
            authScheme = ProviderAuthScheme.ANTHROPIC_API_KEY,
            envVars = listOf("AI_GATEWAY_API_KEY"),
        ),
        ModelProviderSpec(
            id = "cloudflare-workers-ai",
            displayName = "Cloudflare Workers AI",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.cloudflare.com/client/v4/accounts")),
            envVars = listOf("CLOUDFLARE_API_KEY"),
            allowedHosts = setOf("api.cloudflare.com"),
        ),
        ModelProviderSpec(
            id = "cloudflare-ai-gateway",
            displayName = "Cloudflare AI Gateway",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://gateway.ai.cloudflare.com/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://gateway.ai.cloudflare.com/v1"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://gateway.ai.cloudflare.com/v1"),
            ),
            envVars = listOf("CLOUDFLARE_API_KEY"),
            allowedHosts = setOf("gateway.ai.cloudflare.com"),
        ),
        ModelProviderSpec(
            id = "opencode",
            displayName = "OpenCode Zen",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://opencode.ai/zen/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://opencode.ai/zen/v1"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://opencode.ai/zen"),
                ProviderEndpointSpec(ModelApi.GOOGLE_GENERATIVE_AI, "https://opencode.ai/zen/v1"),
            ),
            envVars = listOf("OPENCODE_API_KEY"),
            aliases = setOf("opencode-go"),
        ),
    )

    private fun subscriptionAndLocalProviders(): List<ModelProviderSpec> = listOf(
        ModelProviderSpec(
            id = "openai-codex",
            displayName = "OpenAI Codex (ChatGPT Subscription)",
            defaultApi = ModelApi.OPENAI_CODEX_RESPONSES,
            endpoints = listOf(ProviderEndpointSpec(ModelApi.OPENAI_CODEX_RESPONSES, "https://chatgpt.com/backend-api")),
            authScheme = ProviderAuthScheme.OPENAI_CODEX_OAUTH,
            envVars = listOf("OPENAI_CODEX_ACCESS_TOKEN"),
            aliases = setOf("codex", ModelApi.OPENAI_CODEX_RESPONSES),
        ),
        ModelProviderSpec(
            id = "github-copilot",
            displayName = "GitHub Copilot",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://api.individual.githubcopilot.com"),
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://api.individual.githubcopilot.com"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://api.individual.githubcopilot.com"),
            ),
            authScheme = ProviderAuthScheme.GITHUB_COPILOT,
            envVars = listOf("COPILOT_GITHUB_TOKEN"),
            allowedHosts = setOf("api.githubcopilot.com", "api.business.githubcopilot.com", "api.enterprise.githubcopilot.com"),
            defaultHeaders = mapOf(
                "Copilot-Integration-Id" to "vscode-chat",
                "Editor-Version" to "vscode/1.99.0",
                "Openai-Intent" to "conversation-edits",
            ),
        ),
        ModelProviderSpec(
            id = "ollama",
            displayName = "Ollama",
            defaultApi = ModelApi.OPENAI_COMPLETIONS,
            endpoints = listOf(
                ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, "https://ollama.com/v1"),
                ProviderEndpointSpec(ModelApi.ANTHROPIC_MESSAGES, "https://ollama.com/v1"),
                ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://ollama.com/v1"),
            ),
            authScheme = ProviderAuthScheme.OPTIONAL_BEARER,
            envVars = listOf("OLLAMA_API_KEY"),
            aliases = setOf("ollama_anthropic", "ollama_responses"),
            requiresApiKey = false,
        ),
    )

    private fun compatBearer(
        id: String,
        displayName: String,
        baseUrl: String,
        envVars: List<String>,
    ): ModelProviderSpec = ModelProviderSpec(
        id = id,
        displayName = displayName,
        defaultApi = ModelApi.OPENAI_COMPLETIONS,
        endpoints = listOf(ProviderEndpointSpec(ModelApi.OPENAI_COMPLETIONS, baseUrl)),
        envVars = envVars,
    )
}
