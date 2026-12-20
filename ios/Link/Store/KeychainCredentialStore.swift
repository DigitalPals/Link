import Foundation
import LinkKit
import Security

/// The enrollment credentials as one Keychain item: a generic password (service
/// `nl.digitalpals.link`, account `credentials`) holding them as JSON.
///
/// `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`: a locked phone can still answer a
/// call, the item never leaves this phone and isn't in backups. Before the first unlock
/// after a restart it can't be read: `load()` throws `CredentialStoreError.locked`.
final class KeychainCredentialStore: CredentialStore {
    static let service = "nl.digitalpals.link"

    let service: String
    let account: String

    init(service: String = KeychainCredentialStore.service, account: String = "credentials") {
        self.service = service
        self.account = account
    }

    private var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }

    func load() throws -> Credentials? {
        var q = query
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &out)
        switch status {
        case errSecSuccess:
            guard let data = out as? Data, let c = try? JSONDecoder().decode(Credentials.self, from: data) else {
                Log.store.error("credentials item unreadable")
                throw CredentialStoreError.failed(errSecDecode)
            }
            return c
        case errSecItemNotFound:
            return nil
        case errSecInteractionNotAllowed:
            throw CredentialStoreError.locked
        default:
            Log.store.error("keychain read failed: \(status)")
            throw CredentialStoreError.failed(status)
        }
    }

    func save(_ credentials: Credentials) throws {
        let data = try JSONEncoder().encode(credentials)
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        var status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            let add = query.merging(attributes) { $1 }
            status = SecItemAdd(add as CFDictionary, nil)
        }
        switch status {
        case errSecSuccess: return
        case errSecInteractionNotAllowed: throw CredentialStoreError.locked
        default:
            Log.store.error("keychain write failed: \(status)")
            throw CredentialStoreError.failed(status)
        }
    }

    func clear() {
        let status = SecItemDelete(query as CFDictionary)
        if status != errSecSuccess, status != errSecItemNotFound {
            Log.store.error("keychain delete failed: \(status)")
        }
    }
}
