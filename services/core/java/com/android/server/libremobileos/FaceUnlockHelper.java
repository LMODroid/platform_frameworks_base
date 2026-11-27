/**
 * Copyright (C) 2024-2026 The LibreMobileOS Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.libremobileos;

import static android.hardware.biometrics.BiometricAuthenticator.TYPE_FACE;

import android.content.Context;
import android.hardware.biometrics.BiometricManager.Authenticators;
import android.hardware.biometrics.IBiometricService;
import android.hardware.biometrics.face.IFace;
import android.hardware.biometrics.face.SensorProps;
import android.hardware.face.FaceSensorConfigurations;
import android.hardware.fingerprint.FingerprintManager;
import android.hardware.fingerprint.FingerprintSensorPropertiesInternal;
import android.hardware.fingerprint.IFingerprintAuthenticatorsRegisteredCallback;
import android.os.Environment;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

import com.android.internal.R;
import com.android.server.biometrics.BiometricHandlerProvider;
import com.android.server.biometrics.Utils;

import com.libremobileos.faceunlock.server.FaceHal;

import java.io.File;
import java.util.List;
import java.util.function.Consumer;

/** Registers LMODroid's software face HAL on devices without a face HAL of their own. */
public final class FaceUnlockHelper {
    private static final String TAG = "FaceUnlockHelper";

    public static final String INSTANCE = "lmodroid";
    private static final String FQ_NAME = IFace.DESCRIPTOR + "/" + INSTANCE;

    private static volatile FaceHal sHal;

    private FaceUnlockHelper() {}

    /** Whether there's no face HAL but the face feature, so our HAL should be used. */
    public static boolean useSoftwareFace(Context context) {
        if (Utils.isFaceVirtualEnabled(context)) return false;
        for (String instance : ServiceManager.getDeclaredInstances(IFace.DESCRIPTOR)) {
            if (!"virtual".equals(instance)) return false;
        }
        for (String config : context.getResources().getStringArray(
                R.array.config_biometric_sensors)) {
            final String[] fields = config.split(":");
            if (fields.length == 3 && fields[1].trim().equals(String.valueOf(TYPE_FACE))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Gives our sensor's props to the registrar once the fingerprint sensors are registered,
     * so its ID can't collide with theirs.
     */
    public static void register(Context context, Consumer<SensorProps[]> registrar) {
        final FingerprintManager fingerprintManager =
                context.getSystemService(FingerprintManager.class);
        if (fingerprintManager == null) {
            registerWithFreeId(context, registrar);
            return;
        }
        fingerprintManager.addAuthenticatorsRegisteredCallback(
                new IFingerprintAuthenticatorsRegisteredCallback.Stub() {
                    @Override
                    public void onAllAuthenticatorsRegistered(
                            List<FingerprintSensorPropertiesInternal> sensors) {
                        BiometricHandlerProvider.getInstance().getFaceHandler().post(
                                () -> registerWithFreeId(context, registrar));
                    }
                });
    }

    /** The face HAL behind a FaceProvider's instance name. */
    public static IFace getIFace(String fqName) {
        return FQ_NAME.equals(fqName) ? sHal : FaceSensorConfigurations.getIFace(fqName);
    }

    // The HIDL version's framework state was in settings_face.xml; an AIDL sensor's FaceUtils
    // uses settings_face_<id>.xml, and the cleanup at boot would remove faces it doesn't list.
    private static void moveLegacyEnrollments(int sensorId) {
        final File[] users = new File(Environment.getDataSystemDirectory(), "users")
                .listFiles(File::isDirectory);
        if (users == null) return;
        for (File dir : users) {
            final File legacy = new File(dir, "settings_face.xml");
            final File current = new File(dir, "settings_face_" + sensorId + ".xml");
            if (legacy.exists() && !current.exists() && !legacy.renameTo(current)) {
                Slog.w(TAG, "Can't move " + legacy + " to " + current);
            }
        }
    }

    private static void registerWithFreeId(Context context, Consumer<SensorProps[]> registrar) {
        final IBiometricService biometricService = IBiometricService.Stub.asInterface(
                ServiceManager.getService(Context.BIOMETRIC_SERVICE));
        if (biometricService == null) {
            Slog.e(TAG, "No BiometricService, not registering the face sensor");
            return;
        }
        int sensorId = 0;
        try {
            while (biometricService.getCurrentStrength(sensorId) != Authenticators.EMPTY_SET) {
                sensorId++;
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "Can't find a free sensor ID", e);
            return;
        }
        Slog.i(TAG, "Registering the software face sensor with ID " + sensorId);
        moveLegacyEnrollments(sensorId);
        sHal = new FaceHal(context, sensorId);
        registrar.accept(sHal.getSensorProps());
    }
}
