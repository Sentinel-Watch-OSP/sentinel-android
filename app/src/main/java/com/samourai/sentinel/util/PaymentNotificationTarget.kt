package com.samourai.sentinel.util

/**
 * #730: the collection a payment notification's tap opens.
 *
 * The inbound refresh beneath the notification covers every affected
 * collection, but a notification carries exactly one tap target, and
 * a guess between several is never made: a payment received into
 * exactly one collection opens that collection's details; a payment
 * received into two or more, or one whose collections could not be
 * named, opens Home - exactly where it opened before #730. The id is
 * the collection's own id, the same extra the details screen reads;
 * no address, transaction or key ever rides the intent.
 */
internal fun paymentNotificationTarget(collectionIds: Collection<String>): String? =
    collectionIds.distinct().singleOrNull()
