package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class SystemSimSlotsTest {
    private val context = mock(Context::class.java)
    private val telecom = mock(TelecomManager::class.java)
    private val phone = mock(TelephonyManager::class.java)
    private val account = mock(PhoneAccountHandle::class.java)
    private val subs = mock(SubscriptionManager::class.java)

    init {
        doReturn(telecom).`when`(context).getSystemService(TelecomManager::class.java)
        doReturn(phone).`when`(context).getSystemService(TelephonyManager::class.java)
        doReturn(subs).`when`(context).getSystemService(SubscriptionManager::class.java)
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS)
    }

    @Test fun resolvesActiveAndDefaultSimBySubscriptionWithoutReadingItsNumber() {
        val sim = mock(PhoneAccount::class.java)
        doReturn(true).`when`(sim).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(sim).`when`(telecom).getPhoneAccount(account)
        doReturn(listOf(account)).`when`(telecom).callCapablePhoneAccounts
        doReturn(account).`when`(telecom).getDefaultOutgoingPhoneAccount("tel")
        doReturn(42).`when`(phone).getSubscriptionId(account)
        val subscription = mock(SubscriptionInfo::class.java)
        doReturn(42).`when`(subscription).subscriptionId
        doReturn(1).`when`(subscription).simSlotIndex
        doReturn("Test").`when`(subscription).displayName
        doReturn(listOf(subscription)).`when`(subs).activeSubscriptionInfoList

        val slots = SystemSimSlots(context)
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        assertSame(account, slots.accountFor(1))
        assertSame(account, slots.defaultAccount())
        mockStatic(SubscriptionManager::class.java).use { manager ->
            manager.`when`<Int> { SubscriptionManager.getSlotIndex(42) }.thenReturn(1)
            assertEquals(1, slots.slotOf(account))
        }
        verify(sim, atLeastOnce()).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        verifyNoMoreInteractions(sim)
    }

    private fun assertUnavailable() {
        val slots = SystemSimSlots(context)
        assertTrue(slots.active().isEmpty())
        assertNull(slots.slotOf(account))
        assertNull(slots.defaultAccount())
    }

    @Test fun noAccessDoesNotQuerySubscriptionOrTelecom() {
        doReturn(PackageManager.PERMISSION_DENIED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
        assertUnavailable()
        verifyNoInteractions(phone, telecom, subs)
    }

    @Test fun phoneStateAloneDoesNotAllowAccountLookup() {
        doReturn(PackageManager.PERMISSION_DENIED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS)
        val slots = SystemSimSlots(context)
        assertTrue(slots.active().isEmpty())
        assertNull(slots.defaultAccount())
        verifyNoInteractions(phone, telecom, subs)
    }

    @Test fun revocationWhileCheckingSimCapabilityLeavesNoUsableAccount() {
        doReturn(listOf(account)).`when`(telecom).callCapablePhoneAccounts
        doReturn(account).`when`(telecom).getDefaultOutgoingPhoneAccount("tel")
        doThrow(SecurityException()).`when`(telecom).getPhoneAccount(account)
        val slots = SystemSimSlots(context)
        assertNull(slots.accountFor(1))
        assertNull(slots.defaultAccount())
        verify(telecom, times(2)).getPhoneAccount(account)
        verifyNoInteractions(phone, subs)
    }

    @Test fun revocationDuringLookupAlsoFailsClosed() {
        doThrow(SecurityException()).`when`(telecom).callCapablePhoneAccounts
        doThrow(SecurityException()).`when`(phone).getSubscriptionId(account)
        doThrow(SecurityException()).`when`(telecom).getDefaultOutgoingPhoneAccount("tel")
        assertUnavailable()
        verify(telecom).callCapablePhoneAccounts
        verify(phone).getSubscriptionId(account)
        verify(telecom).getDefaultOutgoingPhoneAccount("tel")
    }

    @Test fun cachesActiveSubscriptionsAndRefreshesOnListenerOrExplicitRefresh() {
        val sim = mock(PhoneAccount::class.java)
        doReturn(true).`when`(sim).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(sim).`when`(telecom).getPhoneAccount(account)
        doReturn(listOf(account)).`when`(telecom).callCapablePhoneAccounts
        doReturn(42).`when`(phone).getSubscriptionId(account)
        val subscription = mock(SubscriptionInfo::class.java)
        doReturn(42).`when`(subscription).subscriptionId
        doReturn(1).`when`(subscription).simSlotIndex
        doReturn("Test").`when`(subscription).displayName
        doReturn(listOf(subscription)).`when`(subs).activeSubscriptionInfoList

        var now = 1_000L
        var notifyChange: (() -> Unit)? = null
        val slots = SystemSimSlots(context, { now }) { _, onChanged, onRegistered ->
            notifyChange = onChanged
            onRegistered(true)
        }

        // Repeated calls within the cache window hit SubscriptionManager and Telecom only once.
        repeat(10) {
            assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
            now += 10_000L
        }
        verify(subs, times(1)).activeSubscriptionInfoList
        verify(telecom, times(1)).callCapablePhoneAccounts
        verify(telecom, times(1)).getPhoneAccount(account)
        verify(phone, times(1)).getSubscriptionId(account)

        // OnSubscriptionsChangedListener invalidates immediately.
        checkNotNull(notifyChange).invoke()
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(subs, times(2)).activeSubscriptionInfoList
        verify(telecom, times(2)).callCapablePhoneAccounts

        // Explicit refresh invalidates immediately.
        slots.refresh()
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(subs, times(3)).activeSubscriptionInfoList
        verify(telecom, times(3)).callCapablePhoneAccounts

        // Safety refresh after REFRESH_MILLIS.
        now += SystemSimSlots.REFRESH_MILLIS
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(subs, times(4)).activeSubscriptionInfoList
        verify(telecom, times(4)).callCapablePhoneAccounts

        // Permission loss clears cache and fails closed; re-grant refreshes cleanly.
        doReturn(PackageManager.PERMISSION_DENIED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
        assertTrue(slots.active().isEmpty())
        verify(subs, times(4)).activeSubscriptionInfoList
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(subs, times(5)).activeSubscriptionInfoList
        verify(telecom, times(5)).callCapablePhoneAccounts
    }

    @Test fun unresolvedPhoneAccountUsesShortRefreshWindowUntilRegistered() {
        val sim = mock(PhoneAccount::class.java)
        doReturn(true).`when`(sim).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(sim).`when`(telecom).getPhoneAccount(account)
        doReturn(emptyList<PhoneAccountHandle>()).`when`(telecom).callCapablePhoneAccounts
        doReturn(42).`when`(phone).getSubscriptionId(account)
        val subscription = mock(SubscriptionInfo::class.java)
        doReturn(42).`when`(subscription).subscriptionId
        doReturn(1).`when`(subscription).simSlotIndex
        doReturn("Test").`when`(subscription).displayName
        doReturn(listOf(subscription)).`when`(subs).activeSubscriptionInfoList

        var now = 1_000L
        val slots = SystemSimSlots(context, { now }) { _, _, onRegistered -> onRegistered(true) }
        assertEquals(listOf(SimSlot(1, 42, "Test", null)), slots.active())

        // Telecom finishes registering the SIM's PhoneAccount shortly afterwards.
        doReturn(listOf(account)).`when`(telecom).callCapablePhoneAccounts
        now += SystemSimSlots.FALLBACK_BURST_MILLIS
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(telecom, times(2)).callCapablePhoneAccounts
    }

    /** A moment with no SIM listed (a radio restart) is read again within seconds, never kept for minutes. */
    @Test fun anEmptySubscriptionListUsesTheShortRefreshWindow() {
        val sim = mock(PhoneAccount::class.java)
        doReturn(true).`when`(sim).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(sim).`when`(telecom).getPhoneAccount(account)
        doReturn(listOf(account)).`when`(telecom).callCapablePhoneAccounts
        doReturn(42).`when`(phone).getSubscriptionId(account)
        val subscription = mock(SubscriptionInfo::class.java)
        doReturn(42).`when`(subscription).subscriptionId
        doReturn(1).`when`(subscription).simSlotIndex
        doReturn("Test").`when`(subscription).displayName
        doReturn(emptyList<SubscriptionInfo>()).`when`(subs).activeSubscriptionInfoList

        var now = 1_000L
        val slots = SystemSimSlots(context, { now }) { _, _, onRegistered -> onRegistered(true) }
        assertTrue(slots.active().isEmpty())
        // Within the short window the empty answer is reused, so a burst of lookups stays cheap.
        now += SystemSimSlots.FALLBACK_BURST_MILLIS - 1
        assertTrue(slots.active().isEmpty())
        verify(subs, times(1)).activeSubscriptionInfoList

        // The SIM is listed again: an incoming call two seconds later finds its account.
        doReturn(listOf(subscription)).`when`(subs).activeSubscriptionInfoList
        now += 1
        assertEquals(listOf(SimSlot(1, 42, "Test", account)), slots.active())
        verify(subs, times(2)).activeSubscriptionInfoList
        assertTrue(SystemSimSlots.FALLBACK_BURST_MILLIS < SystemSimSlots.REFRESH_MILLIS)
    }
}
