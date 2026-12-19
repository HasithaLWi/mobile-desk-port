fn main() {
    let protoc_path = protoc_bin_vendored::protoc_bin_path()
        .expect("Failed to locate vendored protoc binary");
    std::env::set_var("PROTOC", protoc_path);

    let proto_file = "../../../proto/bridge.proto";
    println!("cargo:rerun-if-changed={proto_file}");

    prost_build::Config::new()
        .compile_protos(&[proto_file], &["../../../proto"])
        .expect("Failed to compile proto/bridge.proto");
}
