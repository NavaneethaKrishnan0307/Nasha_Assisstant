package com.lovebot.connect.assistant.control

import com.lovebot.connect.assistant.model.DeviceActionCommand
import java.util.Locale

sealed interface WhatsAppTurnOutcome {
    /** Message was not handled by WhatsApp flow (pass through to normal AI / tools). */
    data object NotHandled : WhatsAppTurnOutcome

    /** Speak and show reply immediately without launching external WhatsApp intent yet. */
    data class Respond(
        val replyText: String,
        val quickActions: List<WhatsAppQuickAction> = emptyList()
    ) : WhatsAppTurnOutcome

    /** Needs Android READ_CONTACTS runtime permission before looking up / authorizing contact. */
    data class RequestContactsPermission(
        val promptMessage: String
    ) : WhatsAppTurnOutcome

    /** Permission and confirmation satisfied — ready to invoke WhatsAppMessageSender on IO. */
    data class ReadyToSend(
        val messageText: String,
        val contact: AuthorizedContact? = null,
        val group: AuthorizedGroup? = null
    ) : WhatsAppTurnOutcome
}

class WhatsAppVoiceCoordinator(
    private val controlManager: ControlManagerRepository,
    private val deviceContactLookup: DeviceContactLookup
) {
    private sealed interface PendingInteraction {
        data class AwaitingAuthorizationConfirmation(
            val command: WhatsAppParsedCommand,
            val singleCandidate: DeviceContactMatch?
        ) : PendingInteraction

        data class AwaitingAuthContactSelection(
            val command: WhatsAppParsedCommand,
            val candidates: List<DeviceContactMatch>,
            val alreadyConfirmedAuthorization: Boolean
        ) : PendingInteraction

        data class AwaitingAuthorizedContactChoice(
            val messageText: String,
            val candidates: List<AuthorizedContact>
        ) : PendingInteraction

        data class AwaitingAuthorizedGroupChoice(
            val messageText: String,
            val candidates: List<AuthorizedGroup>
        ) : PendingInteraction

        data class AwaitingSendConfirmation(
            val messageText: String,
            val contact: AuthorizedContact? = null,
            val group: AuthorizedGroup? = null
        ) : PendingInteraction

        data class AwaitingContactsPermissionForAuth(
            val command: WhatsAppParsedCommand
        ) : PendingInteraction
    }

    private var pending: PendingInteraction? = null

    fun clearPending() {
        pending = null
    }

    fun hasPendingInteraction(): Boolean = pending != null

    /**
     * Evaluates an incoming user utterance. Handles active multi-turn confirmations/disambiguations
     * first; otherwise parses direct WhatsApp commands.
     */
    fun handleUserUtterance(text: String): WhatsAppTurnOutcome {
        val currentPending = pending
        if (currentPending != null) {
            val followUp = handlePendingFollowUp(text, currentPending)
            if (followUp != null) {
                return followUp
            }
            // User changed topic completely; clear stale pending WhatsApp state.
            pending = null
        }

        val parsed = WhatsAppVoiceCommandParser.parse(text) ?: return WhatsAppTurnOutcome.NotHandled
        return evaluateCommand(parsed)
    }

    /**
     * Evaluates a structured [DeviceActionCommand] of type "send_whatsapp" returned by the backend AI.
     */
    fun handleBackendDeviceAction(action: DeviceActionCommand): WhatsAppTurnOutcome {
        val parsed = WhatsAppParsedCommand(
            messageText = action.messageText.orEmpty().trim(),
            recipientName = action.contactName?.trim()?.takeIf { it.isNotEmpty() },
            phoneNumber = action.phoneNumber?.trim()?.takeIf { it.isNotEmpty() },
            isGroup = action.isGroup == true,
            explicitWhatsApp = true
        )
        return evaluateCommand(parsed)
    }

    fun onContactsPermissionResult(granted: Boolean): WhatsAppTurnOutcome? {
        val permState = pending as? PendingInteraction.AwaitingContactsPermissionForAuth ?: return null
        pending = null
        if (!granted) {
            return WhatsAppTurnOutcome.Respond(
                replyText = "Contacts permission was denied, so I couldn't look up ${permState.command.recipientName ?: "that contact"}. You can add and authorize contacts manually in Customization under Control Manager."
            )
        }
        return authorizeAndProceedWithLookup(
            command = permState.command,
            alreadyConfirmed = true
        )
    }

    private fun evaluateCommand(command: WhatsAppParsedCommand): WhatsAppTurnOutcome {
        if (command.messageText.isBlank()) {
            return WhatsAppTurnOutcome.Respond(
                replyText = "Please tell me what message you want to send on WhatsApp."
            )
        }

        val settings = controlManager.getSettings()
        if (!settings.whatsappMessagingEnabled) {
            pending = null
            return WhatsAppTurnOutcome.Respond(
                replyText = "WhatsApp messaging is currently disabled in Control Manager."
            )
        }

        val decision = controlManager.evaluateRecipientPermission(
            recipientName = command.recipientName,
            phoneNumber = command.phoneNumber,
            isGroup = command.isGroup
        )

        return when (decision) {
            RecipientPermissionDecision.DisabledGlobally -> {
                pending = null
                WhatsAppTurnOutcome.Respond(
                    replyText = "WhatsApp messaging is currently disabled in Control Manager."
                )
            }

            RecipientPermissionDecision.MissingRecipient -> {
                pending = null
                WhatsAppTurnOutcome.Respond(
                    replyText = "Please tell me which authorized contact or group should receive that WhatsApp message."
                )
            }

            is RecipientPermissionDecision.ContactDisabled -> {
                pending = null
                WhatsAppTurnOutcome.Respond(
                    replyText = "${decision.contact.name} is currently disabled in Control Manager. Enable ${decision.contact.name} in Customization under Control Manager before sending messages."
                )
            }

            is RecipientPermissionDecision.GroupDisabled -> {
                pending = null
                WhatsAppTurnOutcome.Respond(
                    replyText = "${decision.group.name} group is currently disabled in Control Manager. Enable it in Customization under Control Manager before sending messages."
                )
            }

            is RecipientPermissionDecision.AmbiguousContacts -> {
                val listText = decision.matches.mapIndexed { idx, c ->
                    "${idx + 1}. ${c.name} (${c.phoneNumber})"
                }.joinToString(", ")
                pending = PendingInteraction.AwaitingAuthorizedContactChoice(
                    messageText = command.messageText,
                    candidates = decision.matches
                )
                WhatsAppTurnOutcome.Respond(
                    replyText = "I found multiple contacts matching ${decision.query}: $listText. Which contact would you like to message?",
                    quickActions = decision.matches.mapIndexed { idx, c ->
                        WhatsAppQuickAction(
                            label = "${idx + 1}. ${c.name}",
                            promptText = "${idx + 1}",
                            isPrimary = false
                        )
                    } + WhatsAppQuickAction(label = "Cancel", promptText = "Cancel")
                )
            }

            is RecipientPermissionDecision.AmbiguousGroups -> {
                val listText = decision.matches.mapIndexed { idx, g ->
                    "${idx + 1}. ${g.name}"
                }.joinToString(", ")
                pending = PendingInteraction.AwaitingAuthorizedGroupChoice(
                    messageText = command.messageText,
                    candidates = decision.matches
                )
                WhatsAppTurnOutcome.Respond(
                    replyText = "I found multiple authorized groups matching ${decision.query}: $listText. Which group would you like to message?",
                    quickActions = decision.matches.mapIndexed { idx, g ->
                        WhatsAppQuickAction(
                            label = "${idx + 1}. ${g.name}",
                            promptText = "${idx + 1}",
                            isPrimary = false
                        )
                    } + WhatsAppQuickAction(label = "Cancel", promptText = "Cancel")
                )
            }

            is RecipientPermissionDecision.Unauthorized -> {
                handleUnauthorizedRecipient(command, decision)
            }

            is RecipientPermissionDecision.AllowedContact -> {
                val queriedName = command.recipientName?.trim().orEmpty()
                val isExactName = queriedName.isNotEmpty() &&
                    ControlManagerRepository.normalizeName(queriedName) ==
                    ControlManagerRepository.normalizeName(decision.contact.name)
                if (!isExactName && queriedName.isNotEmpty() && deviceContactLookup.hasContactsPermission()) {
                    val deviceMatches = deviceContactLookup.findContactsByName(queriedName)
                    val hasOtherSimilarlyNamedDeviceContact = deviceMatches.any { dm ->
                        !ControlManagerRepository.phoneNumbersMatch(
                            dm.normalizedNumber,
                            decision.contact.normalizedNumber
                        )
                    }
                    if (hasOtherSimilarlyNamedDeviceContact) {
                        pending = PendingInteraction.AwaitingSendConfirmation(
                            messageText = command.messageText,
                            contact = decision.contact
                        )
                        return WhatsAppTurnOutcome.Respond(
                            replyText = "I found multiple people named $queriedName in your contacts, and only ${decision.contact.name} (${decision.contact.phoneNumber}) is authorized. Send \"${command.messageText}\" to ${decision.contact.name}?",
                            quickActions = listOf(
                                WhatsAppQuickAction("Confirm Send", "Confirm", isPrimary = true),
                                WhatsAppQuickAction("Cancel", "Cancel")
                            )
                        )
                    }
                }
                proceedToContactSend(decision.contact, command.messageText, settings)
            }

            is RecipientPermissionDecision.AllowedGroup -> {
                proceedToGroupSend(decision.group, command.messageText, settings)
            }
        }
    }

    private fun handleUnauthorizedRecipient(
        command: WhatsAppParsedCommand,
        decision: RecipientPermissionDecision.Unauthorized
    ): WhatsAppTurnOutcome {
        if (decision.isGroup) {
            pending = PendingInteraction.AwaitingAuthorizationConfirmation(
                command = command.copy(isGroup = true, recipientName = decision.recipientName),
                singleCandidate = null
            )
            return WhatsAppTurnOutcome.Respond(
                replyText = "${decision.recipientName} group is not authorized in Control Manager. Would you like to authorize this WhatsApp group?",
                quickActions = listOf(
                    WhatsAppQuickAction("Authorize Group", "Yes, authorize", isPrimary = true),
                    WhatsAppQuickAction("Cancel", "Cancel")
                )
            )
        }

        if (command.phoneNumber != null) {
            val label = command.recipientName ?: command.phoneNumber
            pending = PendingInteraction.AwaitingAuthorizationConfirmation(
                command = command,
                singleCandidate = DeviceContactMatch(
                    name = label,
                    phoneNumber = command.phoneNumber,
                    normalizedNumber = ControlManagerRepository.normalizePhoneNumber(command.phoneNumber)
                )
            )
            return WhatsAppTurnOutcome.Respond(
                replyText = "$label is not authorized in Control Manager. Would you like to authorize this contact?",
                quickActions = listOf(
                    WhatsAppQuickAction("Authorize", "Yes, authorize", isPrimary = true),
                    WhatsAppQuickAction("Cancel", "Cancel")
                )
            )
        }

        val queryName = decision.recipientName
        if (deviceContactLookup.hasContactsPermission()) {
            val matches = deviceContactLookup.findContactsByName(queryName)
            if (matches.size > 1) {
                val listText = matches.mapIndexed { idx, c ->
                    "${idx + 1}. ${c.name} (${c.phoneNumber})"
                }.joinToString(", ")
                pending = PendingInteraction.AwaitingAuthContactSelection(
                    command = command,
                    candidates = matches,
                    alreadyConfirmedAuthorization = false
                )
                return WhatsAppTurnOutcome.Respond(
                    replyText = "$queryName is not authorized in Control Manager, and I found multiple contacts: $listText. Which contact would you like to authorize?",
                    quickActions = matches.mapIndexed { idx, c ->
                        WhatsAppQuickAction(
                            label = "${idx + 1}. ${c.name}",
                            promptText = "${idx + 1}"
                        )
                    } + WhatsAppQuickAction("Cancel", "Cancel")
                )
            }
            val single = matches.firstOrNull()
            pending = PendingInteraction.AwaitingAuthorizationConfirmation(
                command = command,
                singleCandidate = single
            )
            val display = if (single != null) {
                "${single.name} (${single.phoneNumber})"
            } else {
                queryName
            }
            return WhatsAppTurnOutcome.Respond(
                replyText = "$display is not authorized in Control Manager. Would you like to authorize this contact?",
                quickActions = listOf(
                    WhatsAppQuickAction("Authorize", "Yes, authorize", isPrimary = true),
                    WhatsAppQuickAction("Cancel", "Cancel")
                )
            )
        }

        pending = PendingInteraction.AwaitingAuthorizationConfirmation(
            command = command,
            singleCandidate = null
        )
        return WhatsAppTurnOutcome.Respond(
            replyText = "$queryName is not authorized in Control Manager. Would you like to authorize this contact?",
            quickActions = listOf(
                WhatsAppQuickAction("Authorize", "Yes, authorize", isPrimary = true),
                WhatsAppQuickAction("Cancel", "Cancel")
            )
        )
    }

    private fun handlePendingFollowUp(
        text: String,
        state: PendingInteraction
    ): WhatsAppTurnOutcome? {
        if (WhatsAppVoiceCommandParser.isNegativeCancellation(text)) {
            pending = null
            return WhatsAppTurnOutcome.Respond("Okay, cancelled. No message was sent.")
        }

        return when (state) {
            is PendingInteraction.AwaitingAuthorizationConfirmation -> {
                if (!WhatsAppVoiceCommandParser.isAffirmativeConfirmation(text)) {
                    return null
                }
                pending = null
                if (state.command.isGroup) {
                    val groupName = state.command.recipientName.orEmpty().trim()
                    if (groupName.isEmpty()) {
                        return WhatsAppTurnOutcome.Respond("I couldn't identify the group name to authorize.")
                    }
                    val authorized = controlManager.addAuthorizedGroup(groupName, enabled = true)
                    return proceedToGroupSend(
                        group = authorized,
                        messageText = state.command.messageText,
                        settings = controlManager.getSettings(),
                        prefixNote = "Authorized ${authorized.name} group. "
                    )
                }

                val preMatched = state.singleCandidate
                if (preMatched != null) {
                    val authorized = controlManager.addAuthorizedContact(
                        name = preMatched.name,
                        phoneNumber = preMatched.phoneNumber,
                        enabled = true
                    )
                    return proceedToContactSend(
                        contact = authorized,
                        messageText = state.command.messageText,
                        settings = controlManager.getSettings(),
                        prefixNote = "Authorized ${authorized.name}. "
                    )
                }

                if (!deviceContactLookup.hasContactsPermission()) {
                    pending = PendingInteraction.AwaitingContactsPermissionForAuth(state.command)
                    return WhatsAppTurnOutcome.RequestContactsPermission(
                        promptMessage = "Please grant Contacts permission so I can look up ${state.command.recipientName ?: "that contact"} to authorize them."
                    )
                }

                authorizeAndProceedWithLookup(state.command, alreadyConfirmed = true)
            }

            is PendingInteraction.AwaitingAuthContactSelection -> {
                val chosen = matchCandidateByText(text, state.candidates) { it.name }
                if (chosen == null) {
                    if (WhatsAppVoiceCommandParser.parse(text) != null) return null
                    val options = state.candidates.mapIndexed { idx, c ->
                        "${idx + 1}. ${c.name} (${c.phoneNumber})"
                    }.joinToString(", ")
                    return WhatsAppTurnOutcome.Respond(
                        replyText = "Please tell me which contact you mean: $options, or say cancel.",
                        quickActions = state.candidates.mapIndexed { idx, c ->
                            WhatsAppQuickAction("${idx + 1}. ${c.name}", "${idx + 1}")
                        } + WhatsAppQuickAction("Cancel", "Cancel")
                    )
                }
                if (state.alreadyConfirmedAuthorization) {
                    pending = null
                    val authorized = controlManager.addAuthorizedContact(
                        name = chosen.name,
                        phoneNumber = chosen.phoneNumber,
                        enabled = true
                    )
                    return proceedToContactSend(
                        contact = authorized,
                        messageText = state.command.messageText,
                        settings = controlManager.getSettings(),
                        prefixNote = "Authorized ${authorized.name}. "
                    )
                } else {
                    pending = PendingInteraction.AwaitingAuthorizationConfirmation(
                        command = state.command.copy(
                            recipientName = chosen.name,
                            phoneNumber = chosen.phoneNumber
                        ),
                        singleCandidate = chosen
                    )
                    return WhatsAppTurnOutcome.Respond(
                        replyText = "Authorize ${chosen.name} (${chosen.phoneNumber}) in Control Manager for WhatsApp messaging?",
                        quickActions = listOf(
                            WhatsAppQuickAction("Authorize", "Yes, authorize", isPrimary = true),
                            WhatsAppQuickAction("Cancel", "Cancel")
                        )
                    )
                }
            }

            is PendingInteraction.AwaitingAuthorizedContactChoice -> {
                val chosen = matchCandidateByText(text, state.candidates) { it.name }
                if (chosen == null) {
                    if (WhatsAppVoiceCommandParser.parse(text) != null) return null
                    return WhatsAppTurnOutcome.Respond(
                        replyText = "Please choose one of the matching contacts by number or full name, or say cancel.",
                        quickActions = state.candidates.mapIndexed { idx, c ->
                            WhatsAppQuickAction("${idx + 1}. ${c.name}", "${idx + 1}")
                        } + WhatsAppQuickAction("Cancel", "Cancel")
                    )
                }
                pending = null
                val settings = controlManager.getSettings()
                if (!settings.whatsappMessagingEnabled) {
                    return WhatsAppTurnOutcome.Respond("WhatsApp messaging is currently disabled in Control Manager.")
                }
                if (!chosen.enabled) {
                    return WhatsAppTurnOutcome.Respond("${chosen.name} is currently disabled in Control Manager.")
                }
                return proceedToContactSend(chosen, state.messageText, settings)
            }

            is PendingInteraction.AwaitingAuthorizedGroupChoice -> {
                val chosen = matchCandidateByText(text, state.candidates) { it.name }
                if (chosen == null) {
                    if (WhatsAppVoiceCommandParser.parse(text) != null) return null
                    return WhatsAppTurnOutcome.Respond(
                        replyText = "Please choose one of the matching groups by number or name, or say cancel.",
                        quickActions = state.candidates.mapIndexed { idx, g ->
                            WhatsAppQuickAction("${idx + 1}. ${g.name}", "${idx + 1}")
                        } + WhatsAppQuickAction("Cancel", "Cancel")
                    )
                }
                pending = null
                val settings = controlManager.getSettings()
                if (!settings.whatsappMessagingEnabled) {
                    return WhatsAppTurnOutcome.Respond("WhatsApp messaging is currently disabled in Control Manager.")
                }
                if (!chosen.enabled) {
                    return WhatsAppTurnOutcome.Respond("${chosen.name} group is currently disabled in Control Manager.")
                }
                return proceedToGroupSend(chosen, state.messageText, settings)
            }

            is PendingInteraction.AwaitingSendConfirmation -> {
                if (!WhatsAppVoiceCommandParser.isAffirmativeConfirmation(text)) {
                    return null
                }
                pending = null
                val settings = controlManager.getSettings()
                if (!settings.whatsappMessagingEnabled) {
                    return WhatsAppTurnOutcome.Respond("WhatsApp messaging is currently disabled in Control Manager.")
                }
                state.contact?.let { contact ->
                    if (!contact.enabled) {
                        return WhatsAppTurnOutcome.Respond("${contact.name} is currently disabled in Control Manager.")
                    }
                    return WhatsAppTurnOutcome.ReadyToSend(
                        messageText = state.messageText,
                        contact = contact
                    )
                }
                state.group?.let { group ->
                    if (!group.enabled) {
                        return WhatsAppTurnOutcome.Respond("${group.name} group is currently disabled in Control Manager.")
                    }
                    return WhatsAppTurnOutcome.ReadyToSend(
                        messageText = state.messageText,
                        group = group
                    )
                }
                return WhatsAppTurnOutcome.Respond("No recipient was selected.")
            }

            is PendingInteraction.AwaitingContactsPermissionForAuth -> null
        }
    }

    private fun authorizeAndProceedWithLookup(
        command: WhatsAppParsedCommand,
        alreadyConfirmed: Boolean
    ): WhatsAppTurnOutcome {
        val name = command.recipientName.orEmpty().trim()
        if (name.isEmpty()) {
            return WhatsAppTurnOutcome.Respond(
                "Please open Control Manager under Customization to add and authorize this contact."
            )
        }
        val matches = deviceContactLookup.findContactsByName(name)
        return when {
            matches.isEmpty() -> {
                WhatsAppTurnOutcome.Respond(
                    replyText = "I couldn't find a phone number for $name in your contacts. Please open Customization under Control Manager and tap Add Contact to authorize $name."
                )
            }
            matches.size == 1 -> {
                val chosen = matches.first()
                val authorized = controlManager.addAuthorizedContact(
                    name = chosen.name,
                    phoneNumber = chosen.phoneNumber,
                    enabled = true
                )
                proceedToContactSend(
                    contact = authorized,
                    messageText = command.messageText,
                    settings = controlManager.getSettings(),
                    prefixNote = "Authorized ${authorized.name}. "
                )
            }
            else -> {
                val listText = matches.mapIndexed { idx, c ->
                    "${idx + 1}. ${c.name} (${c.phoneNumber})"
                }.joinToString(", ")
                pending = PendingInteraction.AwaitingAuthContactSelection(
                    command = command,
                    candidates = matches,
                    alreadyConfirmedAuthorization = alreadyConfirmed
                )
                WhatsAppTurnOutcome.Respond(
                    replyText = "I found multiple contacts matching $name: $listText. Which one should I authorize?",
                    quickActions = matches.mapIndexed { idx, c ->
                        WhatsAppQuickAction("${idx + 1}. ${c.name}", "${idx + 1}")
                    } + WhatsAppQuickAction("Cancel", "Cancel")
                )
            }
        }
    }

    private fun proceedToContactSend(
        contact: AuthorizedContact,
        messageText: String,
        settings: ControlManagerSettings,
        prefixNote: String = ""
    ): WhatsAppTurnOutcome {
        if (settings.requireConfirmationBeforeSending) {
            pending = PendingInteraction.AwaitingSendConfirmation(
                messageText = messageText,
                contact = contact
            )
            val actionVerb = if (settings.activeIntegrationUsesCloudApi) "send" else "prepare"
            return WhatsAppTurnOutcome.Respond(
                replyText = "${prefixNote}Do you want me to $actionVerb \"$messageText\" to ${contact.name} on WhatsApp?",
                quickActions = listOf(
                    WhatsAppQuickAction("Confirm", "Confirm", isPrimary = true),
                    WhatsAppQuickAction("Cancel", "Cancel")
                )
            )
        }
        pending = null
        return WhatsAppTurnOutcome.ReadyToSend(
            messageText = messageText,
            contact = contact
        )
    }

    private fun proceedToGroupSend(
        group: AuthorizedGroup,
        messageText: String,
        settings: ControlManagerSettings,
        prefixNote: String = ""
    ): WhatsAppTurnOutcome {
        if (settings.requireConfirmationBeforeSending) {
            pending = PendingInteraction.AwaitingSendConfirmation(
                messageText = messageText,
                group = group
            )
            return WhatsAppTurnOutcome.Respond(
                replyText = "${prefixNote}Do you want me to prepare \"$messageText\" for the ${group.name} WhatsApp group?",
                quickActions = listOf(
                    WhatsAppQuickAction("Confirm", "Confirm", isPrimary = true),
                    WhatsAppQuickAction("Cancel", "Cancel")
                )
            )
        }
        pending = null
        return WhatsAppTurnOutcome.ReadyToSend(
            messageText = messageText,
            group = group
        )
    }

    private fun <T> matchCandidateByText(
        rawText: String,
        items: List<T>,
        nameSelector: (T) -> String
    ): T? {
        val norm = rawText.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
        if (norm.isEmpty() || items.isEmpty()) return null

        val indexFromOrdinal = when {
            norm == "1" || norm.contains("first") || norm == "one" || norm == "number 1" || norm == "option 1" -> 0
            norm == "2" || norm.contains("second") || norm == "two" || norm == "number 2" || norm == "option 2" -> 1
            norm == "3" || norm.contains("third") || norm == "three" || norm == "number 3" || norm == "option 3" -> 2
            norm == "4" || norm.contains("fourth") || norm == "four" || norm == "number 4" || norm == "option 4" -> 3
            else -> norm.toIntOrNull()?.minus(1)
        }
        if (indexFromOrdinal != null && indexFromOrdinal in items.indices) {
            return items[indexFromOrdinal]
        }

        val exact = items.filter {
            ControlManagerRepository.normalizeName(nameSelector(it)) == norm
        }
        if (exact.size == 1) return exact.first()

        val tokens = ControlManagerRepository.tokenizeName(norm)
        if (tokens.isNotEmpty()) {
            val tokenMatches = items.filter { item ->
                val candidateTokens = ControlManagerRepository.tokenizeName(
                    ControlManagerRepository.normalizeName(nameSelector(item))
                )
                tokens.any { t -> candidateTokens.any { ct -> ct == t } }
            }
            if (tokenMatches.size == 1) return tokenMatches.first()
        }

        return null
    }
}
