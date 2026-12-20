package nl.digitalpals.link.contacts

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import androidx.activity.result.contract.ActivityResultContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The system's contact picker for one phone number (ACTION_PICK on
 * Phone.CONTENT_URI). Needs no permission: the picker grants Link read access
 * to the one row the person picked, and nothing else.
 */
class PickPhoneNumber : ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit): Intent = Intent(Intent.ACTION_PICK, Phone.CONTENT_URI)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == Activity.RESULT_OK) intent?.data else null

    companion object {
        /** The picked row's number as saved in the address book, or null. */
        suspend fun read(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.query(uri, arrayOf(Phone.NUMBER), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (e: RuntimeException) {
                Log.w("LinkContacts", "can't read the picked number: ${e.javaClass.simpleName}")
                null
            }
        }
    }
}
