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
import java.util.UUID

@OptIn(ExperimentalKtorApi::class)
fun Route.equipamentoRotas(
    repositorio: RepositorioDeEquipamentos,
    repositorioEmprestimos: RepositorioDeEmprestimos? = null
) {
    // Listar e cadastrar
    get {
        val statusParam = call.request.queryParameters["status"]?.let {
            runCatching { StatusEquipamento.valueOf(it.uppercase()) }.getOrElse {
                throw BadRequestException("Status inválido '$it'. Valores válidos: ${StatusEquipamento.entries.joinToString()}")
            }
        }
        val categoriaParam = call.request.queryParameters["categoria"]
        val limit = (call.request.queryParameters["size"]?.toIntOrNull()
            ?: call.request.queryParameters["limit"]?.toIntOrNull()
            ?: 20).coerceIn(1, 100)
        val offset = call.request.queryParameters["page"]?.toLongOrNull()?.let { it * limit }
            ?: call.request.queryParameters["offset"]?.toLongOrNull()
            ?: 0L

        val equipamentos = repositorio.listar(statusParam, categoriaParam, limit, offset)
        call.respond(HttpStatusCode.OK, equipamentos)
    }.describe {
        summary = "Lista equipamentos com filtros e paginação"
        parameters {
            query("status") { schema = jsonSchema<String>() }
            query("categoria") { schema = jsonSchema<String>() }
            query("page") { schema = jsonSchema<Int>() }
            query("size") { schema = jsonSchema<Int>() }
        }
        responses {
            HttpStatusCode.OK { schema = jsonSchema<List<Equipamento>>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
        }
    }

    post {
        val novo = call.receive<NovoEquipamento>()
        val violacoes = novo.violacoes()
        if (violacoes.isNotEmpty()) {
            throw EntradaInvalida(violacoes)
        }

        val criado = repositorio.adicionar(novo)
        call.response.header(HttpHeaders.Location, "/api/v1/equipamentos/${criado.id}")
        call.respond(HttpStatusCode.Created, criado)
    }.describe {
        summary = "Cadastra um novo equipamento com tag NFC"
        requestBody { schema = jsonSchema<NovoEquipamento>() }
        responses {
            HttpStatusCode.Created { schema = jsonSchema<Equipamento>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            HttpStatusCode.Conflict { schema = jsonSchema<Problema>() }
        }
    }

    // Busca específica por tag NFC
    get("/tag/{tag}") {
        val tag = call.parameters["tag"] ?: throw BadRequestException("Tag NFC não informada")
        val equipamento = repositorio.buscarPorTag(tag) ?: throw EquipamentoNaoEncontrado(tag)
        call.respond(HttpStatusCode.OK, equipamento)
    }.describe {
        summary = "Busca um equipamento pela tag física NFC"
        parameters {
            path("tag") { schema = jsonSchema<String>() }
        }
        responses {
            HttpStatusCode.OK { schema = jsonSchema<Equipamento>() }
            HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
        }
    }

    // Operações por ID
    route("/{id}") {
        get {
            val id = extrairUUID(call.parameters["id"])
            val equipamento = repositorio.buscarPorId(id) ?: throw EquipamentoNaoEncontrado(id.toString())
            call.respond(HttpStatusCode.OK, equipamento)
        }.describe {
            summary = "Busca um equipamento pelo seu identificador UUID"
            parameters {
                path("id") { schema = jsonSchema<String>() }
            }
            responses {
                HttpStatusCode.OK { schema = jsonSchema<Equipamento>() }
                HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
                HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
            }
        }

        put {
            val id = extrairUUID(call.parameters["id"])
            val atualizacao = call.receive<AtualizarEquipamento>()
            val violacoes = atualizacao.violacoes()
            if (violacoes.isNotEmpty()) {
                throw EntradaInvalida(violacoes)
            }

            val atualizado = repositorio.atualizar(id, atualizacao)
            call.respond(HttpStatusCode.OK, atualizado)
        }.describe {
            summary = "Atualiza dados ou status de um equipamento"
            parameters {
                path("id") { schema = jsonSchema<String>() }
            }
            requestBody { schema = jsonSchema<AtualizarEquipamento>() }
            responses {
                HttpStatusCode.OK { schema = jsonSchema<Equipamento>() }
                HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
                HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
                HttpStatusCode.Conflict { schema = jsonSchema<Problema>() }
            }
        }

        delete {
            val id = extrairUUID(call.parameters["id"])
            repositorio.excluir(id)
            call.respond(HttpStatusCode.NoContent)
        }.describe {
            summary = "Inativa ou remove um equipamento pelo ID"
            parameters {
                path("id") { schema = jsonSchema<String>() }
            }
            responses {
                HttpStatusCode.NoContent { }
                HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
                HttpStatusCode.NotFound { schema = jsonSchema<Problema>() }
                HttpStatusCode.Conflict { schema = jsonSchema<Problema>() }
            }
        }

        get("/emprestimos") {
            val id = extrairUUID(call.parameters["id"])
            val limit = (call.request.queryParameters["size"]?.toIntOrNull()
                ?: call.request.queryParameters["limit"]?.toIntOrNull()
                ?: 20).coerceIn(1, 100)
            val offset = call.request.queryParameters["page"]?.toLongOrNull()?.let { it * limit }
                ?: call.request.queryParameters["offset"]?.toLongOrNull()
                ?: 0L
            val emprestimos = repositorioEmprestimos?.listar(
                equipamentoId = id,
                limit = limit,
                offset = offset
            ) ?: emptyList()
            call.respond(HttpStatusCode.OK, emprestimos)
        }.describe {
            summary = "Lista o histórico de empréstimos de um equipamento específico"
            parameters {
                path("id") { schema = jsonSchema<String>() }
                query("page") { schema = jsonSchema<Int>() }
                query("size") { schema = jsonSchema<Int>() }
            }
            responses {
                HttpStatusCode.OK { schema = jsonSchema<List<Emprestimo>>() }
                HttpStatusCode.BadRequest { schema = jsonSchema<Problema>() }
            }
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
