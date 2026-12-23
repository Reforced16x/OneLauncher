package net.minecraft.client.multiplayer;

public class ClientPacketListener {
    public void sendCommand(String command) {}

    public boolean sendUnsignedCommand(String command) {
        return false;
    }
}
