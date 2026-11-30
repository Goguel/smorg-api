package com.smorg

import com.smorg.plugins.executarMigracoesDoAmbiente

// Ponto de entrada da API Principal Ktor:
//   api           sobe o servidor HTTP da API
//   api migrar    aplica apenas as migrações Flyway no banco e encerra (task de pre-deploy / CI)
fun main(args: Array<String>) {
    if (args.firstOrNull() == "migrar") {
        executarMigracoesDoAmbiente()
        return
    }
    io.ktor.server.netty.EngineMain.main(args)
}
