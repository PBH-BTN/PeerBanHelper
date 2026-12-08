---
name: pbh-openapi
description: Add or update PeerBanHelper HTTP contracts in the backend OpenAPI document, including request fields, StdResp payloads, enums, pagination, and non-JSON responses.
---

# Maintain PeerBanHelper OpenAPI contracts

Read the relevant controller and `AGENTS.md` before editing. Treat the handler, the Javalin route roles, and the configured Gson mapper as the source of the HTTP contract.

1. Keep the method, path, handler, and roles in the controller's existing registration location. Use `JavalinWebContainer.documentedRoutes()` to attach the operation to the Javalin endpoint. Read the generated specification at `GET /openapi.json` or open its Swagger UI at `GET /openapi.html`. Both routes use the instance’s normal read authorization. The HTML embeds the specification and renderer so a saved copy opens offline.
2. Use `ApiDoc.json("Get the payload", Payload.class)` for a `StdResp` response, `ApiDoc.json("Complete the operation", Void.class)` for an explicit null payload, and `ApiDoc.paged("List items", Item.class)` for `StdResp<PBHPage<Item>>`. Add `PAGE` and `ORDER_BY` only when the handler accepts those query parameters. Declare actual status codes and media types for streams, downloads, and other special responses.
3. Reuse an existing request type with `body(Dto.class)`. Record field names and constraints for hand-parsed JSON where the handler supplies the contract. For open objects, explain the recognized keys or value rules and leave genuinely dynamic keys open. For configuration variants, document the selector and the accepted nested shape.
4. Add a short `@ApiField("...")` to each exposed DTO field or record component and to each enum constant. Use `@field:ApiField` for Kotlin properties serialized by Gson. Add `required`, `nullable`, or `minLength` when those rules are part of the wire contract. Use descriptions for domain meaning, units, null handling, and defaults. Leave field names and types to the generator.
5. Generate all enum values from Gson's serialized values. Keep per-value descriptions with their constants. For string fields that carry an enum's wire values, list its wire values and their notes with the optional `@ApiField.Value` entries. Describe open strings and numbers with their format, bounds, or examples when the handler defines them.
6. Verify schema fields, actual status codes, and media types against the handler. Check that every documented field and enum value has a description, including nested schemas. Keep route migration and coverage checks scoped to the endpoint groups covered by the change.

Use the existing human review process in `AGENTS.md` for backend changes.
