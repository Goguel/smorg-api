package com.smorg.adapters.http

import com.smorg.domain.*
import io.ktor.http.*
import io.ktor.openapi.jsonSchema
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.describe
import io.ktor.utils.io.ExperimentalKtorApi
import java.time.Instant
import java.util.UUID

@OptIn(ExperimentalKtorApi::class)
fun Route.emprestimoRotas(
    repositorioEmprestimos: RepositorioDeEmprestimos,
    repositorioEquipamentos: RepositorioDeEquipamentos,
    calculadorDePrazos: CalculadorDePrazos = com.smorg.adapters.memoria.CalculadorDePrazosEmMemoria()
) {
    // Listar empréstimos com filtros e paginação
    get {
        val statusParam = call.request.queryParameters["status"]?.let {
            runCatching { StatusEmprestimo.valueOf(it.uppercase()) }.getOrElse {
                throw BadRequestException("Status inválido '$it'. Valores válidos: ${StatusEmprestimo.entries.joinToString()}")
            }
        }
        val usuarioIdParam = call.request.queryParameters["usuario_id"]?.let {
            runCatching { UUID.fromString(it) }.getOrElse {
                throw BadRequestException("usuario_id inválido: não é um UUID válido")
            }
        }
        val equipamentoIdParam = call.request.queryParameters["equipamento_id"]?.let {
            runCatching { UUID.fromString(it) }.getOrElse {
                throw BadRequestException("equipamento_id inválido: não é um UUID válido")
            }
        }

        val limit = (call.request.queryParameters["size"]?.toIntOrNull()
            ?: call.request.queryParameters["limit"]?.toIntOrNull()
            ?: 20).coerceIn(1, 100)
        val offset = call.request.queryParameters["page"]?.toLongOrNull()?.let { it * limit }
            ?: call.request.queryParameters["offset"]?.toLongOrNull()
            ?: 0L

        val emprestimos = repositorioEmprestimos.listar(
            status = statusParam,
            usuarioId = usuarioIdParam,
            equipamentoId = equipamentoIdParam,
            limit = limit,
            offset = offset
        )
        call.respond(HttpStatusCode.OK, emprestimos)
    }.describe {
        summary = "Lista empréstimos com filtros por status, usuário, equipamento e paginação"
        parameters {
            query("status") { schema = jsonSchema<String>() }
            query("usuario_id") { schema = jsonSchema<String>() }
            query("equipamento_id") { schema = jsonSchema<String>() }
            query("page") { schema = jsonSchema<Int>() }
            query("size") { schema = jsonSchema<Int>() }
        }
        responses {
            HttpStatusCode.OK { schema = jsonSchema<List<Emprestimo>>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
        }
    }

    // Registrar retirada (abertura de empréstimo)
    post {
        val novo = call.receive<NovoEmprestimo>()
        val violacoes = novo.violacoes()
        if (violacoes.isNotEmpty()) {
            throw EntradaInvalida(violacoes)
        }

        val equipamento = if (novo.equipamentoId != null) {
            repositorioEquipamentos.buscarPorId(novo.equipamentoId)
                ?: throw EquipamentoNaoEncontrado(novo.equipamentoId.toString())
        } else {
            repositorioEquipamentos.buscarPorTag(novo.nfcTagId!!)
                ?: throw EquipamentoNaoEncontrado(novo.nfcTagId)
        }

        if (equipamento.status != StatusEquipamento.DISPONIVEL) {
            throw EquipamentoIndisponivel(equipamento.nome, equipamento.status)
        }

        val agora = Instant.now()
        val dataRetirada = agora.toString()
        val resultadoPrazo = calculadorDePrazos.calcular(
            DadosCalculoPrazo(
                usuarioId = novo.usuarioId,
                perfilUsuario = novo.perfilUsuario,
                equipamentoId = equipamento.id,
                categoriaEquipamento = equipamento.categoria,
                dataRetirada = dataRetirada
            )
        )
        val dataDevolucaoPrevista = resultadoPrazo.dataDevolucaoPrevista

        val criado = repositorioEmprestimos.criar(
            usuarioId = novo.usuarioId,
            equipamentoId = equipamento.id,
            dataRetirada = dataRetirada,
            dataDevolucaoPrevista = dataDevolucaoPrevista
        )

        // Atualiza estado do equipamento para EMPRESTADO
        repositorioEquipamentos.atualizar(
            id = equipamento.id,
            atualizacao = AtualizarEquipamento(status = StatusEquipamento.EMPRESTADO)
        )

        val resultado = criado.copy(equipamento = equipamento.copy(status = StatusEquipamento.EMPRESTADO))
        call.response.header(HttpHeaders.Location, "/api/v1/emprestimos/${criado.id}")
        call.respond(HttpStatusCode.Created, resultado)
    }.describe {
        summary = "Registra a retirada de um equipamento via NFC e calcula o prazo no serviço Go via gRPC"
        requestBody { schema = jsonSchema<NovoEmprestimo>() }
        responses {
            HttpStatusCode.Created { schema = jsonSchema<Emprestimo>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
            HttpStatusCode.Conflict { schema = jsonSchema<Problema>() }
        }
    }

    // Registrar devolução
    post("/devolucao") {
        val requisicao = call.receive<RegistrarDevolucao>()
        val violacoes = requisicao.violacoes()
        if (violacoes.isNotEmpty()) {
            throw EntradaInvalida(violacoes)
        }

        val equipamentoIdAlvo: UUID = when {
            requisicao.emprestimoId != null -> {
                val emp = repositorioEmprestimos.buscarPorId(requisicao.emprestimoId)
                    ?: throw EmprestimoNaoEncontrado(requisicao.emprestimoId.toString())
                emp.equipamentoId
            }
            requisicao.equipamentoId != null -> requisicao.equipamentoId
            else -> {
                val eq = repositorioEquipamentos.buscarPorTag(requisicao.nfcTagId!!)
                    ?: throw EquipamentoNaoEncontrado(requisicao.nfcTagId)
                eq.id
            }
        }

        val emprestimoAtivo = repositorioEmprestimos.buscarAtivoPorEquipamento(equipamentoIdAlvo)
            ?: throw ItemNaoEmprestado(equipamentoIdAlvo.toString())

        val agora = Instant.now()
        val dataReal = agora.toString()
        val prazoPrevisto = runCatching { Instant.parse(emprestimoAtivo.dataDevolucaoPrevista) }.getOrNull()
        val atrasado = prazoPrevisto?.let { agora.isAfter(it) } ?: false

        val atualizado = repositorioEmprestimos.registrarDevolucao(
            emprestimoId = emprestimoAtivo.id,
            dataDevolucaoReal = dataReal,
            devolvidoComAtraso = atrasado
        )

        // Devolve o equipamento para DISPONIVEL
        val eqAtualizado = repositorioEquipamentos.atualizar(
            id = equipamentoIdAlvo,
            atualizacao = AtualizarEquipamento(status = StatusEquipamento.DISPONIVEL)
        )

        call.respond(HttpStatusCode.OK, atualizado.copy(equipamento = eqAtualizado))
    }.describe {
        summary = "Registra a devolução de um equipamento emprestado via tag NFC ou ID"
        requestBody { schema = jsonSchema<RegistrarDevolucao>() }
        responses {
            HttpStatusCode.OK { schema = jsonSchema<Emprestimo>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
            HttpStatusCode.UnprocessableEntity { schema = jsonSchema<Problema>() }
        }
    }

    // Consulta por ID
    get("/{id}") {
        val id = extrairUUID(call.parameters["id"])
        val emprestimo = repositorioEmprestimos.buscarPorId(id)
            ?: throw EmprestimoNaoEncontrado(id.toString())
        val equipamento = repositorioEquipamentos.buscarPorId(emprestimo.equipamentoId)
        call.respond(HttpStatusCode.OK, emprestimo.copy(equipamento = equipamento))
    }.describe {
        summary = "Consulta os detalhes de um empréstimo pelo seu identificador UUID"
        parameters {
            path("id") { schema = jsonSchema<String>() }
        }
        responses {
            HttpStatusCode.OK { schema = jsonSchema<Emprestimo>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
        }
    }
}

private fun extrairUUID(param: String?): UUID {
    if (param.isNullOrBlank()) {
        throw BadRequestException("Identificador (ID) ausente na requisição")
    }
    return runCatching { UUID.fromString(param) }.getOrElse {
        throw BadRequestException("Identificador inválido: '$param' não é um UUID válido")
    }
}
