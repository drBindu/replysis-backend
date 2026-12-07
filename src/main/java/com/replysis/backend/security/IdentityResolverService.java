package com.replysis.backend.security;

import com.google.firebase.auth.FirebaseToken;
import com.replysis.backend.service.AppSeenService;
import com.replysis.backend.service.TrialDeviceGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

// Shared by every controller that needs to accept either a signed-in Firebase user
// OR a not-signed-in guest identified by hardware device ID (the free-trial path).
//
// SECURITY: a request that PRESENTS a Bearer token must succeed or fail on that
// token alone. Falling through to the guest path on a bad token would let an
// attacker with an expired/forged token keep full guest access — and would let
// a signed-in user with a stale token be silently double-tracked as a guest
// device. Guest identity is only considered when NO Authorization header is sent.
@Service
public class IdentityResolverService {

    // Windows MachineGuid / macOS IOPlatformUUID are 36-char UUIDs. Cap length so
    // arbitrary attacker-chosen strings can't be used as Firestore document IDs.
    private static final int MAX_DEVICE_ID_LENGTH = 64;

    @Autowired
    private FirebaseAuthService firebaseAuthService;

    // Only labels who uses which app for the admin page; never part of any decision, and absent in tests.
    @Autowired(required = false)
    private AppSeenService appSeen;

    @Autowired(required = false)
    private TrialDeviceGuard trialDeviceGuard;

    static boolean validDeviceId(String deviceId) {
        if (deviceId == null) return false;
        String d = deviceId.trim();
        return !d.isEmpty() && d.length() <= MAX_DEVICE_ID_LENGTH && d.matches("[A-Za-z0-9\\-_.]+");
    }

    public RequestIdentity resolve(String authHeader, String deviceIdHeader) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            try {
                String token = authHeader.substring("Bearer ".length()).trim();
                FirebaseToken decoded = firebaseAuthService.verify(token);
                if (appSeen != null) appSeen.note("users", decoded.getUid(), AppInfo.current());
                // One free trial per computer. Off the request thread; never part of this request's answer.
                if (trialDeviceGuard != null && validDeviceId(deviceIdHeader))
                    trialDeviceGuard.note(decoded.getUid(), deviceIdHeader.trim());
                return new RequestIdentity(decoded.getUid(), null);
            } catch (Exception e) {
                System.err.println("Token verification failed: " + e.getMessage());
                // Invalid token = unauthenticated. Never downgrade to guest.
                return null;
            }
        }
        if (deviceIdHeader != null && !deviceIdHeader.isBlank()) {
            String deviceId = deviceIdHeader.trim();
            if (!validDeviceId(deviceId)) {
                System.err.println("Rejected malformed device ID");
                return null;
            }
            if (appSeen != null) appSeen.note("anon_devices", deviceId, AppInfo.current());
            return new RequestIdentity(null, deviceId);
        }
        return null;
    }
}
