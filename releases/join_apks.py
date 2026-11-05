import os

def join_parts():
    dir_path = os.path.dirname(os.path.abspath(__file__))
    parts = {}
    for fname in os.listdir(dir_path):
        if ".apk.part" in fname:
            base_name = fname.split(".part")[0]
            parts.setdefault(base_name, []).append(fname)

    for base_name, part_list in parts.items():
        part_list.sort()
        out_path = os.path.join(dir_path, base_name)
        print(f"Recombining {base_name} from {len(part_list)} parts...")
        with open(out_path, "wb") as f_out:
            for p_name in part_list:
                p_path = os.path.join(dir_path, p_name)
                with open(p_path, "rb") as f_in:
                    f_out.write(f_in.read())
        print(f"  Created: {base_name} ({os.path.getsize(out_path) / 1024 / 1024:.1f} MB)")

if __name__ == "__main__":
    join_parts()
