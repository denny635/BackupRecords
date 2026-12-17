package com.tool.fingerdata;

import androidx.appcompat.app.AppCompatActivity;

import android.content.Intent;
import android.os.Bundle;
import android.util.Base64;
import android.widget.TextView;
import android.widget.Toast;

import com.tool.fingerdata.databinding.ActivityMainBinding;
import com.unikrew.faceoff.fingerprint.FingerprintConfig;
import com.unikrew.faceoff.fingerprint.FingerprintHelpers.Wsq;
import com.unikrew.faceoff.fingerprint.FingerprintResponse;
import com.unikrew.faceoff.fingerprint.FingerprintScannerActivity;
import com.unikrew.faceoff.fingerprint.ResultIPC;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    static {
        System.loadLibrary("fingerdata");
    }

    private static final int REQ_FINGERPRINT_SCAN = 0x4644;

    private ActivityMainBinding binding;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        binding.sampleText.setText("Native: " + stringFromJNI());
        binding.captureButton.setOnClickListener(v -> launchFingerprintScanner());
    }

    private void launchFingerprintScanner() {
        try {
            FingerprintConfig config = new FingerprintConfig.Builder()
                    .setFingers(FingerprintConfig.Fingers.EIGHT_FINGERS)
                    .setMode(FingerprintConfig.Mode.EXPORT_WSQ)
                    .setPackPng(false)
                    .setLiveness(false)
                    .setAllowedRetries(-1)
                    .setTimeoutSeconds(90)
                    .setCallerIdentifier("ffid_sdk_flutter")
                    .build();

            Intent intent = new Intent(this, FingerprintScannerActivity.class);
            intent.putExtra(FingerprintScannerActivity.FACEOFF_FINGERPRINT_CONFIG, config);
            startActivityForResult(intent, REQ_FINGERPRINT_SCAN);
        } catch (Throwable t) {
            binding.sampleText.setText("Config/build error: " + t);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FINGERPRINT_SCAN) {
            return;
        }
        if (data == null) {
            binding.sampleText.setText("Scan cancelled (resultCode=" + resultCode + ", no data)");
            return;
        }
        try {
            int responseCode = data.getIntExtra(FingerprintScannerActivity.FINGERPRINT_RESPONSE_CODE, -1);
            FingerprintResponse response = ResultIPC.getInstance().getFingerprintResponse(responseCode);
            if (response == null) {
                binding.sampleText.setText("No fingerprint response for code=" + responseCode);
                return;
            }

            List<Wsq> wsqList = response.getWsqList();
            StringBuilder sb = new StringBuilder();
            sb.append("resultCode=").append(resultCode)
                    .append(" responseCode=").append(responseCode)
                    .append(" response=").append(response.getResponse());
            if (wsqList == null || wsqList.isEmpty()) {
                sb.append("\nNo WSQ data returned.");
                binding.sampleText.setText(sb.toString());
                return;
            }

            sb.append("\nWSQ count: ").append(wsqList.size());
            StringBuilder json = new StringBuilder();
            json.append("{\"wsqList\":[");
            for (int i = 0; i < wsqList.size(); i++) {
                Wsq wsq = wsqList.get(i);
                String b64 = wsq.getBinaryBase64ObjectWSQ();
                int b64Len = b64 == null ? 0 : b64.length();
                int rawLen = b64 == null ? 0 : Base64.decode(b64, Base64.DEFAULT).length;
                sb.append("\n[").append(i).append("] pos=").append(wsq.getFingerPositionCode())
                        .append(" nfiq=").append(wsq.getNfiq())
                        .append(" base64Chars=").append(b64Len)
                        .append(" bytes=").append(rawLen);
                if (i > 0) json.append(',');
                json.append("{\"fingerPositionCode\":").append(wsq.getFingerPositionCode())
                        .append(",\"nfiq\":").append(wsq.getNfiq())
                        .append(",\"binaryBase64ObjectWSQ\":\"").append(b64 == null ? "" : b64).append("\"}");
            }
            json.append("]}");

            File outDir = new File(getFilesDir(), "fingerprints");
            if (!outDir.exists()) outDir.mkdirs();
            File outFile = new File(outDir, "last_wsq.json");
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
            sb.append("\nSaved: ").append(outFile.getAbsolutePath());
            binding.sampleText.setText(sb.toString());
            Toast.makeText(this, "Captured " + wsqList.size() + " WSQ", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            binding.sampleText.setText("Result parse error: " + t);
        }
    }

    public native String stringFromJNI();
}
