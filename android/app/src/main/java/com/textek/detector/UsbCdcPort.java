package com.textek.detector;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class UsbCdcPort {
    interface LineListener {
        void onLine(String line);
        void onDisconnected(String reason);
    }

    static final int VENDOR_ID = 0x303A;
    static final int PRODUCT_ID = 0x1001;
    private static final int CDC_CONTROL = 2;
    private static final int CDC_DATA = 10;

    static boolean isCompatible(UsbDevice device) {
        if (device == null || device.getVendorId() != VENDOR_ID) return false;
        boolean hasControl = false;
        boolean hasData = false;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getInterfaceClass() == CDC_CONTROL) hasControl = true;
            if (candidate.getInterfaceClass() != CDC_DATA) continue;
            boolean bulkIn = false;
            boolean bulkOut = false;
            for (int e = 0; e < candidate.getEndpointCount(); e++) {
                UsbEndpoint endpoint = candidate.getEndpoint(e);
                if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) bulkIn = true;
                if (endpoint.getDirection() == UsbConstants.USB_DIR_OUT) bulkOut = true;
            }
            if (bulkIn && bulkOut) hasData = true;
        }
        return hasControl && hasData;
    }

    static String identifier(UsbDevice device) {
        return device == null ? "none" : String.format(java.util.Locale.US,
                "%04X:%04X", device.getVendorId(), device.getProductId());
    }

    private final UsbDeviceConnection connection;
    private final UsbInterface controlInterface;
    private final UsbInterface dataInterface;
    private final UsbEndpoint inEndpoint;
    private final UsbEndpoint outEndpoint;
    private volatile boolean closed;

    private UsbCdcPort(UsbDeviceConnection connection, UsbInterface controlInterface,
                       UsbInterface dataInterface, UsbEndpoint inEndpoint,
                       UsbEndpoint outEndpoint) {
        this.connection = connection;
        this.controlInterface = controlInterface;
        this.dataInterface = dataInterface;
        this.inEndpoint = inEndpoint;
        this.outEndpoint = outEndpoint;
    }

    static UsbCdcPort open(UsbManager manager, UsbDevice device) throws IOException {
        UsbInterface control = null;
        UsbInterface data = null;
        UsbEndpoint bulkIn = null;
        UsbEndpoint bulkOut = null;

        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getInterfaceClass() == CDC_CONTROL && control == null) {
                control = candidate;
            }
            if (candidate.getInterfaceClass() != CDC_DATA) continue;
            UsbEndpoint candidateIn = null;
            UsbEndpoint candidateOut = null;
            for (int e = 0; e < candidate.getEndpointCount(); e++) {
                UsbEndpoint endpoint = candidate.getEndpoint(e);
                if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) candidateIn = endpoint;
                if (endpoint.getDirection() == UsbConstants.USB_DIR_OUT) candidateOut = endpoint;
            }
            if (candidateIn != null && candidateOut != null && data == null) {
                data = candidate;
                bulkIn = candidateIn;
                bulkOut = candidateOut;
            }
        }
        if (control == null || data == null || bulkIn == null || bulkOut == null) {
            throw new IOException("Compatible CDC ACM interfaces were not found on "
                    + identifier(device));
        }

        UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) throw new IOException("Android could not open the USB device");
        boolean controlClaimed = connection.claimInterface(control, true);
        boolean dataClaimed = control == data || connection.claimInterface(data, true);
        if (!controlClaimed || !dataClaimed) {
            connection.close();
            throw new IOException("Could not claim CDC interfaces");
        }

        byte[] lineCoding = new byte[]{
                0x00, (byte) 0xC2, 0x01, 0x00, // 115200 little-endian
                0x00, // one stop bit
                0x00, // no parity
                0x08  // eight data bits
        };
        int lineResult = connection.controlTransfer(0x21, 0x20, 0,
                control.getId(), lineCoding, lineCoding.length, 1000);
        int stateResult = connection.controlTransfer(0x21, 0x22, 0x03,
                control.getId(), null, 0, 1000);
        if (lineResult < 0 || stateResult < 0) {
            if (control != data) connection.releaseInterface(data);
            connection.releaseInterface(control);
            connection.close();
            throw new IOException("CDC 115200 8N1 configuration failed");
        }
        return new UsbCdcPort(connection, control, data, bulkIn, bulkOut);
    }

    synchronized boolean writeLine(String line) {
        if (closed) return false;
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        int written = connection.bulkTransfer(outEndpoint, bytes, bytes.length, 1000);
        return written == bytes.length;
    }

    void readLoop(LineListener listener) {
        byte[] packet = new byte[Math.max(64, inEndpoint.getMaxPacketSize())];
        ByteArrayOutputStream line = new ByteArrayOutputStream(256);
        try {
            while (!closed) {
                int count = connection.bulkTransfer(inEndpoint, packet, packet.length, 500);
                if (count < 0) continue;
                for (int i = 0; i < count; i++) {
                    int value = packet[i] & 0xFF;
                    if (value == '\n') {
                        String text = line.toString(StandardCharsets.UTF_8.name()).trim();
                        line.reset();
                        if (!text.isEmpty()) listener.onLine(text);
                    } else if (value != '\r') {
                        if (line.size() < 8192) line.write(value);
                        else line.reset();
                    }
                }
            }
        } catch (Exception error) {
            if (!closed) listener.onDisconnected(error.getMessage());
        } finally {
            if (!closed) listener.onDisconnected("USB read ended");
        }
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        if (controlInterface != dataInterface) connection.releaseInterface(dataInterface);
        connection.releaseInterface(controlInterface);
        connection.close();
    }
}
