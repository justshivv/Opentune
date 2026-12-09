import SwiftUI

/** Pair this iPhone with your other devices, and move the music between them. */
struct DevicesView: View {
    @EnvironmentObject private var connect: ConnectController
    @State private var link = ""
    @State private var invalid = false

    var body: some View {
        Form {
            if connect.paired {
                Section {
                    if connect.devices.isEmpty {
                        Text("Looking for your devices. Open OpenTune on them.").foregroundStyle(.secondary)
                    }
                    ForEach(connect.devices) { device in
                        VStack(alignment: .leading, spacing: 8) {
                            Text(device.name)
                            if let track = device.track {
                                Text("\(device.playing ? "Playing" : "Paused"): \(track.title)").font(.footnote).foregroundStyle(.secondary)
                            }
                            HStack {
                                Button("Play there") { connect.move(to: device) }
                                if device.track != nil { Button("Play here") { connect.playHere(from: device) } }
                            }
                            .buttonStyle(.bordered)
                        }
                    }
                } header: {
                    Text("Your devices")
                } footer: {
                    Text("This iPhone can be reached while OpenTune is open or playing.")
                }
                Section { Button("Disconnect this iPhone", role: .destructive) { connect.unpair() } }
            } else {
                Section {
                    TextField("Paste the pairing link", text: $link)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    Button("Connect") { invalid = !connect.pair(link) }.disabled(link.isEmpty)
                } footer: {
                    Text("On your computer, open OpenTune's Devices settings, choose Add a device and copy the link.")
                }
            }
        }
        .navigationTitle("Devices")
        .alert("That isn't a pairing link", isPresented: $invalid) {}
        .alert(connect.notice ?? "", isPresented: Binding(get: { connect.notice != nil }, set: { if !$0 { connect.notice = nil } })) {}
    }
}
