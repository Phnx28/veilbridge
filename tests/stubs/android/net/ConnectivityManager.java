package android.net;

public class ConnectivityManager {
    public static class NetworkCallback {
        public void onAvailable(Network network) {}
    }

    public void registerNetworkCallback(NetworkRequest req, NetworkCallback cb) {}
    public void unregisterNetworkCallback(NetworkCallback cb) {}
}
